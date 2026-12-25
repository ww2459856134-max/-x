package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	_ "embed"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

//go:embed cacert.pem
var caPEM []byte

// 构建时由 -ldflags "-X main.buildTag=<versionName>" 注入，启动时打到 stderr，
// App 端诊断日志用它确认隧道二进制的实际版本。
var buildTag = "dev"

const (
	apiTunnels = "https://hostc.dev/api/tunnels"
	protocol   = "6"
	windowSize = 256 * 1024
	frameOpen  = 1
	frameHead  = 2
	frameData  = 3
	frameText  = 4
	frameEnd   = 5
	frameReset = 6
	frameWindow = 7
)

// Android 上 Go 的纯解析器拿不到系统 DNS 配置，会兜底去问 [::1]:53 被拒；
// 系统解析失败时改走公共 DNS 兜底（阿里/腾讯/谷歌），解析出 A 记录后按 IP 直连。
var fallbackDNS = []string{"223.5.5.5", "119.29.29.29", "8.8.8.8"}

func resolveIP4(ctx context.Context, host string) ([]string, error) {
	if ip := net.ParseIP(host); ip != nil {
		if v4 := ip.To4(); v4 != nil { return []string{v4.String()}, nil }
		return nil, fmt.Errorf("%s 无 IPv4 地址", host)
	}
	var ips []string
	if addrs, err := net.DefaultResolver.LookupIPAddr(ctx, host); err == nil {
		for _, a := range addrs {
			if v4 := a.IP.To4(); v4 != nil { ips = append(ips, v4.String()) }
		}
	}
	// Android 上 Go 的纯解析器拿不到系统 DNS 配置，会兜底去问 [::1]:53 被拒；
	// 系统解析失败时改走公共 DNS 兜底（阿里/腾讯/谷歌）。
	if len(ips) == 0 {
		for _, server := range fallbackDNS {
			r := &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
				return (&net.Dialer{Timeout: 5 * time.Second}).DialContext(ctx, "udp", server+":53")
			}}
			addrs, err := r.LookupIPAddr(ctx, host)
			if err == nil {
				for _, a := range addrs {
					if v4 := a.IP.To4(); v4 != nil { ips = append(ips, v4.String()) }
				}
				if len(ips) > 0 { break }
			}
		}
	}
	return ips, nil
}

func dial4(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return (&net.Dialer{Timeout: 15 * time.Second, KeepAlive: 30 * time.Second}).DialContext(ctx, "tcp4", addr)
	}
	ips, err := resolveIP4(ctx, host)
	if err != nil { return nil, err }
	if len(ips) > 4 { ips = ips[:4] }
	var lastErr error
	for _, ip := range ips {
		c, derr := (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}).DialContext(ctx, "tcp4", net.JoinHostPort(ip, port))
		if derr == nil { return c, nil }
		lastErr = derr
	}
	if lastErr == nil { lastErr = fmt.Errorf("%s 无可用 IPv4 地址", host) }
	return nil, lastErr
}

func roots() *x509.CertPool {
	p := x509.NewCertPool()
	p.AppendCertsFromPEM(caPEM)
	return p
}

type tunnelInfo struct {
	ID         string `json:"id"`
	URL        string `json:"url"`
	ConnectURL string `json:"connectUrl"`
	Token      string `json:"token"`
}

func createTunnel() (*tunnelInfo, error) {
	client := &http.Client{
		Timeout: 35 * time.Second,
		Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots()}, DialContext: dial4},
	}
	req, err := http.NewRequest("POST", apiTunnels, nil)
	if err != nil { return nil, err }
	req.Header.Set("hostc-protocol", protocol)
	req.Header.Set("User-Agent", "TouchTool-Browser-Control")
	resp, err := client.Do(req)
	if err != nil { return nil, err }
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode != 201 {
		return nil, fmt.Errorf("hostc API %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var info tunnelInfo
	if err := json.Unmarshal(body, &info); err != nil { return nil, err }
	if info.URL == "" || info.ConnectURL == "" || info.Token == "" {
		return nil, fmt.Errorf("hostc API returned invalid tunnel")
	}
	return &info, nil
}

type message struct {
	Method    string     `json:"method"`
	Path      string     `json:"path"`
	Headers   [][]string `json:"headers"`
	Body      bool       `json:"body"`
	Websocket *[]string  `json:"websocket,omitempty"`
	Status    int        `json:"status"`
	Protocol  *string    `json:"protocol,omitempty"`
}

type stream struct {
	s      *session
	id     uint32
	open   message
	credit int64
	cond   *sync.Cond
	closed bool
	cancel context.CancelFunc
	pipeW  *io.PipeWriter
	ws     *websocket.Conn

	// 带请求体的 HTTP：先缓冲完整 body 再转发。手机的 HTTPS 服务只认 Content-Length、
	// 显式拒绝 Transfer-Encoding: chunked，流式 pipe 会把它编码成 chunked 导致请求挂死。
	bodyBuf  *bytes.Buffer
	bodyDone bool
	// 本流已缓冲的请求体字节数（由 st.mu 保护），用于会话级总量统计。
	buffered int64

	mu sync.Mutex
}

func (st *stream) grant(n int64) {
	st.mu.Lock(); st.credit += n; st.mu.Unlock(); st.cond.Broadcast()
}

func (st *stream) spend(n int64) bool {
	st.mu.Lock()
	for st.credit < n && !st.closed { st.cond.Wait() }
	if st.closed { st.mu.Unlock(); return false }
	st.credit -= n
	st.mu.Unlock()
	return true
}

func (st *stream) close() {
	st.mu.Lock()
	if st.closed { st.mu.Unlock(); return }
	st.closed = true
	st.mu.Unlock()
	st.cond.Broadcast()
	if st.cancel != nil { st.cancel() }
	if st.pipeW != nil { st.pipeW.Close() }
	if st.ws != nil { st.ws.Close() }
}

type session struct {
	ws        *websocket.Conn
	target    *url.URL
	publicURL string
	writeMu   sync.Mutex
	streamsMu sync.Mutex
	streams   map[uint32]*stream
	closed    chan struct{}
	// 会话级请求体缓冲总量：公网 URL 知晓者可并发开流，
	// 没有总量上限时每流 24MB 足以打满手机内存。
	bodyBufBytes atomic.Int64
}

// maxTotalBodyBuffer：整个隧道同时缓冲的请求体上限。
const maxTotalBodyBuffer = 64 << 20

func (s *session) sendFrame(typ byte, id uint32, payload []byte) {
	buf := make([]byte, 5+len(payload))
	buf[0] = typ
	binary.BigEndian.PutUint32(buf[1:5], id)
	copy(buf[5:], payload)
	s.writeMu.Lock()
	err := s.ws.WriteMessage(websocket.BinaryMessage, buf)
	s.writeMu.Unlock()
	if err != nil { s.close() }
}

func (s *session) sendTextFrame(typ byte, id uint32) { s.sendFrame(typ, id, nil) }

func (s *session) close() {
	select { case <-s.closed: default: close(s.closed) }
	_ = s.ws.Close()
	s.streamsMu.Lock()
	for _, st := range s.streams { st.close() }
	s.streams = map[uint32]*stream{}
	s.streamsMu.Unlock()
}

func (s *session) run() error {
	done := make(chan error, 1)
	go func() {
		s.writeMu.Lock()
		s.ws.WriteMessage(websocket.TextMessage, []byte("hostc:ping"))
		s.writeMu.Unlock()
		ticker := time.NewTicker(15 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-s.closed:
				return
			case <-ticker.C:
				s.writeMu.Lock()
				err := s.ws.WriteMessage(websocket.TextMessage, []byte("hostc:ping"))
				s.writeMu.Unlock()
				if err != nil { return }
			}
		}
	}()
	go func() {
		for {
			_ = s.ws.SetReadDeadline(time.Now().Add(45 * time.Second))
			mt, data, err := s.ws.ReadMessage()
			if err != nil { done <- err; return }
			if mt == websocket.TextMessage { continue }
			if len(data) < 5 { continue }
			typ := data[0]
			id := binary.BigEndian.Uint32(data[1:5])
			payload := data[5:]
			switch typ {
			case frameOpen:
				var open message
				fmt.Fprintln(os.Stderr, "hostc open frame "+fmt.Sprint(id))
				if err := json.Unmarshal(payload, &open); err != nil { fmt.Fprintln(os.Stderr, "hostc open json: "+err.Error()); continue }
				st := &stream{s: s, id: id, open: open, credit: windowSize}
				if open.Body && open.Websocket == nil { st.bodyBuf = &bytes.Buffer{} }
				st.cond = sync.NewCond(&st.mu)
				s.streamsMu.Lock()
				if _, exists := s.streams[id]; exists { s.streamsMu.Unlock(); continue }
				s.streams[id] = st
				s.streamsMu.Unlock()
				if open.Websocket != nil {
					go s.startWebSocket(st)
				} else {
					go s.startHTTP(st)
				}
			default:
				s.streamsMu.Lock()
				st := s.streams[id]
				s.streamsMu.Unlock()
				if st != nil { s.receive(st, typ, payload) }
			}
		}
	}()
	err := <-done
	s.close()
	return err
}

func (s *session) receive(st *stream, typ byte, payload []byte) {
	if st.open.Websocket != nil {
		s.receiveWS(st, typ, payload)
		return
	}
	switch typ {
	case frameData:
		st.mu.Lock()
		if st.bodyBuf != nil {
			// 与 startHTTP 的加锁读并发，写同样必须持锁（原实现存在数据竞争）。
			st.bodyBuf.Write(payload)
			st.buffered += int64(len(payload))
		}
		st.mu.Unlock()
		if st.bodyBuf != nil {
			if s.bodyBufBytes.Add(int64(len(payload))) > maxTotalBodyBuffer {
				s.failStream(st, "global request-body buffer limit exceeded")
				return
			}
			if len(payload) > 0 { s.sendFrame(frameWindow, st.id, uint32Payload(uint32(len(payload)))) }
		}
	case frameEnd:
		if st.bodyBuf != nil {
			st.mu.Lock(); st.bodyDone = true; st.mu.Unlock(); st.cond.Broadcast()
		}
	case frameReset:
		s.finish(st)
	case frameWindow:
		if len(payload) == 4 { st.grant(int64(binary.BigEndian.Uint32(payload))) }
	}
}

func (s *session) finish(st *stream) {
	st.mu.Lock()
	if st.buffered > 0 { s.bodyBufBytes.Add(-st.buffered); st.buffered = 0 }
	st.mu.Unlock()
	s.streamsMu.Lock()
	delete(s.streams, st.id)
	s.streamsMu.Unlock()
	st.close()
}

func uint32Payload(v uint32) []byte {
	b := make([]byte, 4); binary.BigEndian.PutUint32(b, v); return b
}

func (s *session) startHTTP(st *stream) {
	target := *s.target
	target.Path = ""
	target.RawQuery = ""
	transport := &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
		Proxy: nil,
		DisableCompression: true,
		ForceAttemptHTTP2: false,
		ResponseHeaderTimeout: 120 * time.Second,
	}
	defer transport.CloseIdleConnections()
	reqURL := target
	reqURL.Path = ""
	reqURL.RawPath = ""
	reqURL = *target.ResolveReference(&url.URL{Path: st.open.Path})
	// ResolveReference can treat a leading // as a host; reject that.
	if reqURL.Host != target.Host { s.failStream(st, "request path escapes target"); return }
	ctx, cancel := context.WithCancel(context.Background())
	st.cancel = cancel
	var body io.Reader
	var bodyBytes []byte
	if st.open.Body {
		// 缓冲完整请求体（上限 24MB，覆盖配对/快速指令/壁纸上传），带 Content-Length 转发。
		// 用 cond 等待收齐，不再轮询。
		const maxRequestBody = 24 << 20
		deadline := time.Now().Add(30 * time.Second)
		st.mu.Lock()
		for {
			done, size := st.bodyDone, st.bodyBuf.Len()
			if done || size > maxRequestBody || st.closed { break }
			if time.Now().After(deadline) { st.mu.Unlock(); s.failStream(st, "request body timeout"); return }
			st.cond.Wait()
		}
		bodyBytes = append([]byte(nil), st.bodyBuf.Bytes()...)
		st.bodyBuf.Reset()
		if st.buffered > 0 { s.bodyBufBytes.Add(-st.buffered); st.buffered = 0 }
		st.mu.Unlock()
		if len(bodyBytes) > maxRequestBody { s.failStream(st, "request body too large"); return }
		body = bytes.NewReader(bodyBytes)
	}
	fmt.Fprintln(os.Stderr, "hostc local request: "+st.open.Method+" "+st.open.Path+" -> "+reqURL.String()+" target="+s.target.String())
	req, err := http.NewRequestWithContext(ctx, st.open.Method, reqURL.String(), body)
	if err != nil { s.failStream(st, err.Error()); return }
	req.Host = headerValue(st.open.Headers, "host", req.Host)
	for _, kv := range st.open.Headers {
		if len(kv) != 2 { continue }
		k := kv[0]
		if strings.EqualFold(k, "host") || strings.EqualFold(k, "content-length") || strings.EqualFold(k, "connection") || strings.EqualFold(k, "transfer-encoding") { continue }
		req.Header.Add(k, kv[1])
	}
	if st.open.Body { req.ContentLength = int64(len(bodyBytes)) } else { req.ContentLength = 0 }
	client := &http.Client{Transport: transport}
	resp, err := client.Do(req)
	if err != nil { fmt.Fprintln(os.Stderr, "hostc local http: "+err.Error()); fmt.Println("TOUCHTOOL_TUNNEL_ERROR=本地服务转发失败: "+err.Error()); s.failStream(st, "local server: "+err.Error()); return }
	defer resp.Body.Close()
	bodyPresent := st.open.Method != "HEAD" && resp.StatusCode >= 200 && resp.StatusCode != 204 && resp.StatusCode != 205 && resp.StatusCode != 304
	heads := [][]string{}
	for k, vals := range resp.Header {
		if isHopHeader(k) { continue }
		for _, v := range vals { heads = append(heads, []string{k, v}) }
	}
	fmt.Fprintln(os.Stderr, "hostc local response: "+fmt.Sprint(resp.StatusCode))
	headJSON, _ := json.Marshal(map[string]any{"status": resp.StatusCode, "headers": heads, "body": bodyPresent})
	s.sendFrame(frameHead, st.id, headJSON)
	if !bodyPresent { s.finish(st); return }
	buf := make([]byte, 64*1024)
	for {
		n, err := resp.Body.Read(buf)
		if n > 0 {
			if !st.spend(int64(n)) { return }
			s.sendFrame(frameData, st.id, buf[:n])
		}
		if err != nil {
			if err == io.EOF { s.sendTextFrame(frameEnd, st.id) } else { s.sendFrame(frameReset, st.id, []byte("local response failed: "+err.Error())) }
			s.finish(st)
			return
		}
	}
}

func (s *session) failStream(st *stream, msg string) {
	s.sendFrame(frameReset, st.id, []byte(msg))
	s.finish(st)
}

func (s *session) startWebSocket(st *stream) {
	target := *s.target
	wsURL := *target.ResolveReference(&url.URL{Path: st.open.Path})
	if wsURL.Host != target.Host { s.failStream(st, "request path escapes target"); return }
	if target.Scheme == "https" { wsURL.Scheme = "wss" } else { wsURL.Scheme = "ws" }
	header := http.Header{}
	for _, kv := range st.open.Headers {
		if len(kv) != 2 { continue }
		if strings.EqualFold(kv[0], "host") || strings.EqualFold(kv[0], "connection") || strings.EqualFold(kv[0], "upgrade") || strings.EqualFold(kv[0], "sec-websocket-key") || strings.EqualFold(kv[0], "sec-websocket-version") || strings.EqualFold(kv[0], "sec-websocket-extensions") { continue }
		header.Add(kv[0], kv[1])
	}
	dialer := websocket.Dialer{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, HandshakeTimeout: 30 * time.Second, Subprotocols: openSubprotocols(st.open.Websocket)}
	conn, resp, err := dialer.Dial(wsURL.String(), header)
	if err != nil {
		fmt.Fprintln(os.Stderr, "hostc local websocket error: "+err.Error())
		if resp != nil {
			heads := [][]string{}
			for k, vals := range resp.Header { if isHopHeader(k) { continue }; for _, v := range vals { heads = append(heads, []string{k, v}) } }
			headJSON, _ := json.Marshal(map[string]any{"status": resp.StatusCode, "headers": heads, "body": false})
			s.sendFrame(frameHead, st.id, headJSON)
		} else { s.failStream(st, "local websocket: "+err.Error()) }
		s.finish(st)
		return
	}
	st.ws = conn
	// 官方客户端仅在本地 WS 协商出子协议时才带 protocol 字段（空值省略）；
	// 云端对空字符串 protocol 的 101 Head 会直接以 502 拒绝访客握手。
	headMap := map[string]any{"status": 101, "headers": [][]string{}, "body": false}
	if sp := conn.Subprotocol(); sp != "" { headMap["protocol"] = sp }
	headJSON, _ := json.Marshal(headMap)
	s.sendFrame(frameHead, st.id, headJSON)
	fmt.Fprintln(os.Stderr, "hostc local websocket open")
	for {
		mt, data, err := conn.ReadMessage()
		if err != nil {
			code := 1006; reason := err.Error()
			var ce *websocket.CloseError
			if e, ok := err.(*websocket.CloseError); ok { ce = e; code = ce.Code; reason = ce.Text }
			_ = code
			end := closePayload(code, reason)
			s.sendFrame(frameEnd, st.id, end)
			s.finish(st)
			return
		}
		if mt == websocket.TextMessage { s.sendFrame(frameText, st.id, data) } else { s.sendFrame(frameData, st.id, data) }
	}
}

func (s *session) receiveWS(st *stream, typ byte, payload []byte) {
	fmt.Fprintln(os.Stderr, "hostc ws frame "+fmt.Sprint(typ)+" "+st.open.Path)
	switch typ {
	case frameData, frameText:
		if st.ws != nil {
			mt := websocket.BinaryMessage
			if typ == frameText { mt = websocket.TextMessage }
			if err := st.ws.WriteMessage(mt, payload); err != nil { s.finish(st) }
		}
	case frameEnd:
		code, reason := parseClose(payload)
		if st.ws != nil { _ = st.ws.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, reason), time.Now().Add(2*time.Second)) }
		s.finish(st)
	case frameReset:
		s.finish(st)
	}
}

func openSubprotocols(p *[]string) []string { if p == nil { return nil }; return *p }

func isHopHeader(k string) bool {
	switch strings.ToLower(k) {
	case "connection", "transfer-encoding", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade":
		return true
	}
	return false
}

func headerValue(headers [][]string, name, fallback string) string {
	for _, kv := range headers { if len(kv) == 2 && strings.EqualFold(kv[0], name) { return kv[1] } }
	return fallback
}

func closePayload(code int, reason string) []byte {
	b := make([]byte, 2+len(reason))
	binary.BigEndian.PutUint16(b, uint16(code))
	copy(b[2:], reason)
	return b
}

func parseClose(payload []byte) (int, string) {
	if len(payload) < 2 { return 1005, "" }
	return int(binary.BigEndian.Uint16(payload[:2])), string(payload[2:])
}

func connect(info *tunnelInfo, target string) (*session, int, error) {
	targetURL, err := url.Parse(target)
	if err != nil { return nil, 0, err }
	header := http.Header{}
	header.Set("Authorization", "Bearer "+info.Token)
	header.Set("hostc-protocol", protocol)
	dialer := websocket.Dialer{TLSClientConfig: &tls.Config{RootCAs: roots()}, HandshakeTimeout: 35 * time.Second, NetDialContext: dial4}
	conn, resp, err := dialer.Dial(info.ConnectURL, header)
	if err != nil {
		code := 0
		if resp != nil {
			code = resp.StatusCode
			resp.Body.Close() // 重连循环长期运行，不关会累积 fd
		}
		return nil, code, err
	}
	s := &session{ws: conn, target: targetURL, publicURL: info.URL, streams: map[uint32]*stream{}, closed: make(chan struct{})}
	fmt.Fprintln(os.Stderr, "hostc websocket connected")
	return s, 0, nil
}

func run(target string) error {
	fmt.Fprintln(os.Stderr, "hostc build "+buildTag)
	info, err := createTunnel()
	if err != nil { return err }
	fmt.Println("TOUCHTOOL_TUNNEL_URL=" + info.URL)
	fmt.Fprintln(os.Stderr, "hostc tunnel ready: "+info.URL)
	backoff := 2 * time.Second
	for {
		s, code, err := connect(info, target)
		if err != nil {
			if code == 404 || code == 401 {
				info, err = createTunnel()
				if err != nil { return err }
				fmt.Println("TOUCHTOOL_TUNNEL_URL=" + info.URL)
				continue
			}
			fmt.Fprintln(os.Stderr, "hostc connect: "+err.Error())
		// 透出到 App 界面：隧道已发布但长连接失败时，用户能直接看到原因
		fmt.Println("TOUCHTOOL_TUNNEL_ERROR=云端长连接失败: " + err.Error())
			time.Sleep(backoff); if backoff < 30*time.Second { backoff *= 2 }; continue
		}
		backoff = 2 * time.Second
		err = s.run()
		if err != nil { fmt.Fprintln(os.Stderr, "hostc tunnel: "+err.Error()) }
		fmt.Fprintln(os.Stderr, "hostc websocket ended")
		var ce *websocket.CloseError
		if e, ok := err.(*websocket.CloseError); ok { ce = e; _ = ce }
		if ce != nil && (ce.Code == 4001 || ce.Code == 4002) { return err }
		time.Sleep(2 * time.Second)
	}
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: hostc-android <target-url>")
		os.Exit(2)
	}
	// Keep DNS on Android: resolver reads /etc/resolv.conf, which is bind-mounted from stdin.
	// stdout is line-buffered so the app can show the public URL immediately.
	if err := run(os.Args[1]); err != nil {
		fmt.Fprintln(os.Stderr, "TOUCHTOOL_TUNNEL_ERROR="+err.Error())
		os.Exit(1)
	}
}

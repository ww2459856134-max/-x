#!/usr/bin/env python3
"""生成带签名的 update.json（App 内检查更新用）—— 参数化版（2026-12-26，manifestVersion 2）。

用法:
  python3 gen_update.py --apk <release.apk> --tag <v261226_xxxx> \
      --notes "更新说明" --key <EC私钥PEM> \
      [--prev-manifest <旧update.json> --prev-apk <旧apk>]  # 可重复，最多 3 对，生成多基线差量 \
      [--out-dir <输出目录>] [--push]

行为:
  - 自动从 APK 读取 versionCode/versionName（可用 --code/--name 覆盖）
  - 自动计算 SHA-256 与大小
  - 每对 --prev-manifest/--prev-apk 生成一个差量 patch（touchtool-b-<baseCode>.patch），
    写入 patches 数组；收益门槛：patchSize > 全量 70% 的基线自动放弃
  - 兼容老客户端（manifestVersion 1）：把「最新的一对基线」同时写入旧版扁平 patch* 字段
  - 双钥反向验签（primary 必须验过，VERIFY_OK 门禁）
  - --push 时把清单同步推送到仓库 main/master 分支（App 三源之一直接生效）
    仓库根目录可用环境变量 TTPUB_REPO_ROOT 覆盖（CI 用）
"""
import argparse, base64, json, os, subprocess, sys, tempfile, shutil

REQUIRE_BSDIFF = """bsdiff 命令未找到，请先安装：sudo apt-get install bsdiff
（必须用标准 C bsdiff 生成 patch，与 App 内 BsPatch（ofntin 语义）严格配对）"""

PUB_KEYS = [
    # primary：当前签名私钥对应的公钥
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE80LWYETZKcGv9S6fj5dpzwr8KhitKcCbLwlUjNFBZ6jDanoPmbqwxwyLJxUnNkMsmoelvH/cjLM5Cpn/F1ohDQ==",
    # backup：上一代公钥（密钥轮换过渡）
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEmxFM5tzV16ROr1OM28sgxvIFrgs/zTyV5X5V06PiWUb7AxTgb10eeYAbshieZC8Uqu5RJI2KlTnrstLDxBETQA==",
]
REPO = "ww2459856134-max/-x"
PROXIES = ["https://gh-proxy.com/", "https://gh-proxy.org/",
           "https://gh.monlor.com/", "https://edgeone.gh-proxy.org/", "https://ghproxy.monkeyray.net/"]
REPO_ROOT = "/tmp/tt-repo"


def sha256_file(path):
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def apk_info(apk):
    """用 aapt 读取 versionCode/versionName；不可用时返回 (None, None)。"""
    import glob
    for bt in sorted(glob.glob(os.path.join(os.environ.get("ANDROID_HOME", "/opt/android-sdk"),
                                            "build-tools", "*")), reverse=True):
        aapt = os.path.join(bt, "aapt")
        if os.path.isfile(aapt):
            try:
                out = subprocess.run([aapt, "dump", "badging", apk], capture_output=True, text=True, check=True).stdout
                code = name = None
                for line in out.splitlines():
                    if line.startswith("package:"):
                        for kv in line.split():
                            if kv.startswith("versionCode="):
                                code = int(kv.split("=", 1)[1].strip("'"))
                            elif kv.startswith("versionName="):
                                name = kv.split("=", 1)[1].strip("'")
                return code, name
            except Exception as e:
                print(f"aapt 失败: {e}", file=sys.stderr)
    return None, None


def sign(payload: dict, key_path: str) -> tuple:
    payload_bytes = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    with tempfile.TemporaryDirectory() as d:
        pb, sig, pk = os.path.join(d, "p.bin"), os.path.join(d, "p.sig"), os.path.join(d, "pub")
        open(pb, "wb").write(payload_bytes)
        subprocess.run(["openssl", "dgst", "-sha256", "-sign", key_path, "-out", sig, pb], check=True)
        signature = base64.b64encode(open(sig, "rb").read()).decode()
        verified = False
        for i, pub_b64 in enumerate(PUB_KEYS):
            der = base64.b64decode(pub_b64)
            open(pk, "wb").write(der)
            pem = subprocess.run(["openssl", "pkey", "-pubin", "-inform", "DER", "-in", pk],
                                 capture_output=True, check=True).stdout
            open(pk, "wb").write(pem)
            v = subprocess.run(["openssl", "dgst", "-sha256", "-verify", pk, "-signature", sig, pb],
                               capture_output=True, text=True)
            if "Verified OK" in v.stdout:
                if i == 0:
                    verified = True   # primary 必须验过
                else:
                    print("警告：清单只被 backup 公钥验证（primary 不匹配？）", file=sys.stderr)
        if not verified:
            print("VERIFY_FAILED：签名未被 primary 公钥验证", file=sys.stderr)
            sys.exit(1)
    return base64.b64encode(payload_bytes).decode(), signature


def push_manifest(manifest_path: str, message: str):
    repo_root = os.environ.get("TTPUB_REPO_ROOT", REPO_ROOT)
    if not os.path.isdir(repo_root):
        print(f"跳过推送：仓库目录 {repo_root} 不存在", file=sys.stderr)
        return
    shutil.copy(manifest_path, os.path.join(repo_root, "update.json"))
    subprocess.run(["git", "add", "update.json"], cwd=repo_root, check=True)
    subprocess.run(["git", "commit", "-q", "-m", message], cwd=repo_root)
    subprocess.run(["git", "push", "-q", "origin", "HEAD"], cwd=repo_root, check=True)
    subprocess.run(["git", "push", "-q", "origin", "HEAD:master"], cwd=repo_root)
    print("已同步清单到 main/master 分支")


def make_patch(prev_apk, apk, patch_path):
    subprocess.run(["bsdiff", prev_apk, apk, patch_path], check=True)


def patch_entry(base_code, base_sha, psha, psize, tag):
    base_patch_url = f"https://github.com/{REPO}/releases/download/{tag}/touchtool-b-{base_code}.patch"
    return {
        "baseCode": base_code,
        "baseSha256": base_sha,
        "sha256": psha,
        "size": psize,
        "url": base_patch_url,
        "urls": [base_patch_url] + [p + base_patch_url for p in PROXIES],
    }


def flat_fields(entry):
    """manifestVersion 1 兼容字段（老客户端 0247 只认这个）。"""
    return {
        "patchUrl": entry["url"],
        "patchUrls": entry["urls"],
        "patchSha256": entry["sha256"],
        "patchSize": entry["size"],
        "patchBaseCode": entry["baseCode"],
        "patchBaseSha256": entry["baseSha256"],
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--tag", required=True, help="如 v261226_0219")
    ap.add_argument("--notes", required=True)
    ap.add_argument("--key", required=True)
    ap.add_argument("--code", type=int)
    ap.add_argument("--name")
    ap.add_argument("--channel", default="stable")
    ap.add_argument("--min-version-code", type=int, default=0)
    ap.add_argument("--prev-manifest", action="append", default=[],
                    help="旧版 update.json（差量基准信息来源），可重复最多 3 对")
    ap.add_argument("--prev-apk", action="append", default=[],
                    help="旧版 APK（差量 patch 生成输入），与 --prev-manifest 一一配对")
    ap.add_argument("--out-dir", default=".")
    ap.add_argument("--push", action="store_true", help="发布后同步清单到 main/master")
    args = ap.parse_args()

    apk = args.apk
    code, name = apk_info(apk)
    # 门禁：清单版本号必须与 APK 实际值一致，杜绝 --code/--name 手写错号
    # （2026-12-27 事故：清单写 202612477，APK 实际 202612474，低于线上包导致全员无法安装）
    if code is not None and args.code and args.code != code:
        print(f"FATAL：--code {args.code} 与 APK 实际 versionCode {code} 不一致，拒绝生成清单", file=sys.stderr)
        sys.exit(1)
    if name is not None and args.name and args.name != name:
        print(f"FATAL：--name {args.name} 与 APK 实际 versionName {name} 不一致，拒绝生成清单", file=sys.stderr)
        sys.exit(1)
    if args.code:
        code = args.code
    if args.name:
        name = args.name
    if not code or not name:
        print("无法确定 versionCode/versionName，请用 --code/--name 指定", file=sys.stderr)
        sys.exit(1)
    sha, size = sha256_file(apk), os.path.getsize(apk)
    base_url = f"https://github.com/{REPO}/releases/download/{args.tag}/touchtool-b.apk"
    apk_urls = [base_url] + [p + base_url for p in PROXIES]

    payload = {
        "manifestVersion": 2,
        "apkUrl": base_url,
        "apkUrls": apk_urls,
        "channel": args.channel,
        "minVersionCode": args.min_version_code,
        "notes": args.notes,
        "sha256": sha,
        "size": size,
        "versionCode": code,
        "versionName": name,
    }

    # 差量 patch：支持多基线（可重复 --prev-manifest/--prev-apk，按版本号从旧到新）
    entries = []
    pairs = list(zip(args.prev_manifest, args.prev_apk))
    if len(pairs) > 3:
        print("最多支持 3 对基线，已截断", file=sys.stderr)
        pairs = pairs[:3]
    if args.prev_manifest and args.prev_apk and len(args.prev_manifest) != len(args.prev_apk):
        print("--prev-manifest 与 --prev-apk 数量不一致", file=sys.stderr)
        sys.exit(1)
    for prev_manifest, prev_apk in pairs:
        if not prev_manifest or not prev_apk:
            continue
        prev = json.load(open(prev_manifest, encoding="utf-8"))
        prev_code = int(prev["versionCode"])
        if prev_code >= code:
            print(f"基线 {prev_code} 不比当前 {code} 旧，跳过", file=sys.stderr)
            continue
        patch_path = os.path.join(args.out_dir, f"touchtool-b-{prev_code}.patch")
        if not os.path.isfile(patch_path) or os.path.getsize(patch_path) == 0:
            try:
                make_patch(prev_apk, apk, patch_path)
            except FileNotFoundError:
                print(REQUIRE_BSDIFF, file=sys.stderr)
                sys.exit(1)
        psha, psize = sha256_file(patch_path), os.path.getsize(patch_path)
        if psize > size * 0.7:
            # 收益门槛：差量超过全量 70% 时下载+合成不划算，放弃该基线
            print(f"基线 {prev_code}: patch {psize/1048576:.1f} MB 超过全量 70%，放弃", file=sys.stderr)
            os.remove(patch_path)
            continue
        entry = patch_entry(prev_code, prev["sha256"], psha, psize, args.tag)
        entries.append(entry)
        print(f"差量包: base={prev_code} {psize/1048576:.1f} MB（全量 {size/1048576:.1f} MB，"
              f"{psize * 100 // size}%）")
    if entries:
        entries.sort(key=lambda e: e["baseCode"])
        payload["patches"] = entries
        # 兼容 manifestVersion 1 客户端：写入最新基线的扁平字段
        payload.update(flat_fields(entries[-1]))

    payload_b64, signature = sign(payload, args.key)
    manifest = dict(payload)
    manifest["versionCode"] = code
    manifest["versionName"] = name
    manifest["payload"] = payload_b64
    manifest["signature"] = signature
    out = os.path.join(args.out_dir, "update.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print(f"VERIFY_OK  {out}  ({code} {name})")
    if args.push:
        push_manifest(out, f"chore: 同步 {name} 清单到 main/master")


if __name__ == "__main__":
    main()

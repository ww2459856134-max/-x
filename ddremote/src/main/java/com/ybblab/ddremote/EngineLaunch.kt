// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

/**
 * Shell commands to start and supervise the detached remote-display engine,
 * run under a small supervisor that restarts it if it ends unexpectedly.
 */
object EngineLaunch {
    /** 按宿主包名隔离目录与进程名，避免与独立安装的 DD远程 引擎抢锁。 */
    fun directory(packageName: String): String =
        "/data/local/tmp/ddrem-" + packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun processName(packageName: String): String = "ddrem_" + Integer.toHexString(packageName.hashCode())
    private const val MAIN_CLASS = "com.ybblab.ddremote.engine.EngineMain"
    private const val LOG_ROTATE_BYTES = 262_144
    private const val RESTART_DELAY_SECONDS = 5

    fun startCommand(ownApk: String, appUid: Int, packageName: String, requireDevSettings: Boolean = true): String {
        require(appUid >= 10_000) { "invalid app uid" }
        val directory = directory(packageName)
        val processName = processName(packageName)
        val log = "$directory/engine.log"
        val devCheck = if (requireDevSettings) {
            "[ \"\$(settings get global development_settings_enabled 2>/dev/null)\" != 0 ] || break; "
        } else ""
        val supervisor = "while :; do " +
            "app_process /system/bin --nice-name=$processName $MAIN_CLASS $appUid ${quote(packageName)}; " +
            "rc=\$?; echo \"\$(date +%s) supervisor: engine exited rc=\$rc\"; " +
            "[ \$rc -eq 0 ] && break; " +
            "sleep $RESTART_DELAY_SECONDS; " +
            "[ -f \"\$CLASSPATH\" ] || break; " +
            devCheck +
            "done"
        return buildString {
            append("export CLASSPATH=${quote(ownApk)}; ")
            // 先清掉可能卡住/占锁的旧引擎进程，保证本次能拿到锁并重新向 App 投递 Binder
            append("old=\$(pidof $processName 2>/dev/null); [ -n \"\$old\" ] && kill -9 \$old 2>/dev/null; sleep 0.2; ")
            append("umask 077; mkdir -p $directory && chmod 700 $directory || exit 1; ")
            append(": > $directory/reoffer; ")
            append("[ \"\$(wc -c <$log 2>/dev/null || echo 0)\" -gt $LOG_ROTATE_BYTES ] && mv -f $log $log.1; ")
            append("(setsid sh -c ${quote(supervisor)} </dev/null >>$log 2>&1 &); ")
            append("i=0; while [ \$i -lt 30 ] && ! pidof $processName >/dev/null; do sleep 0.1; i=\$((i+1)); done; ")
            append("pidof $processName >/dev/null; rc=\$?; sleep 1; ")
            append("echo '---markers---'; tail -c 4000 $directory/markers.log 2>/dev/null; ")
            append("echo '---engine-log---'; tail -c 4000 $log 2>/dev/null; exit \$rc")
        }
    }

    fun reofferCommand(packageName: String): String {
        val directory = directory(packageName)
        return "if [ -d $directory ]; then : > $directory/reoffer; fi"
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

'use strict';
/*
 * flagsecure_spindle.js -- Spindle 版 FLAG_SECURE 去除脚本
 *
 * 目标：com.tool.flagsecure_demo2（已安装的 demo app）
 *
 * 与 Frida 版的区别
 * -----------------
 * 1) Spindle 没有 Java.perform / Java.choose / setTimeout，脚本加载后直接可用 Java.use / Java.hook
 * 2) 不再用 Java.choose 扫描已有 Activity，改为 hook：
 *      - Activity.onCreate
 *      - Activity.onResume
 *      - Activity.onWindowFocusChanged
 *    这样新 Activity 和重新回到前台的 Activity 都会清掉 FLAG_SECURE
 * 3) PhoneWindow.setFlags 仍然是唯一 choke point：
 *      flags 去掉 0x2000，mask 强制带上 0x2000
 *
 * 用法
 * ----
 *   # 让 spindle server 允许目标包（按你当前环境，二选一）
 *   adb shell setprop persist.spindle.pkg 'com.tool.flagsecure_demo2'
 *
 *   spindle -D <serial> -n com.tool.flagsecure_demo2 \
 *       -l hooks/flagsecure_spindle.js
 *
 *   # 或启动时注入
 *   spindle -D <serial> -f com.tool.flagsecure_demo2 \
 *       -l hooks/flagsecure_spindle.js
 *
 * 如果 attach 时 App 已经在前台，切到后台再切回来，或旋转屏幕，
 * 会触发 onResume / onWindowFocusChanged，从而清掉当前窗口的 FLAG_SECURE。
 */

var CFG = {
    tag: 'flagsecure',
    verbose: true
};

var FLAG_SECURE = 0x00002000;
var stat = {
    setFlags: 0,
    cleared: 0,
    activities: 0,
    installed: [],
    failed: []
};

function log(s) {
    if (CFG.verbose) console.log('[' + CFG.tag + '] ' + s);
}

function hex(v) {
    return '0x' + (v >>> 0).toString(16);
}

function safeInstall(name, fn) {
    try {
        fn();
        stat.installed.push(name);
        log('installed ' + name);
    } catch (e) {
        stat.failed.push(name + ': ' + e);
        log('install FAILED ' + name + ': ' + e);
    }
}

/* -------------------------------------------------------------------------
 * 1) Hook PhoneWindow.setFlags
 * ------------------------------------------------------------------------- */
function installPhoneWindowHook() {
    var PhoneWindow = Java.use('com.android.internal.policy.PhoneWindow');
    var setFlags = PhoneWindow.setFlags.overload('int', 'int');

    setFlags.implementation = function (flags, mask) {
        var stripped = (flags & ~FLAG_SECURE) | 0;
        var newMask = (mask | FLAG_SECURE) | 0;
        stat.setFlags++;
        if (stat.setFlags <= 40 || (flags & FLAG_SECURE) !== 0) {
            log('setFlags(' + hex(flags) + ', ' + hex(mask) + ') -> flags=' +
                hex(stripped) + ' mask=' + hex(newMask));
        }
        // Spindle: 改参数后调用原实现
        return this.setFlags.overload('int', 'int').call(this, stripped, newMask);
    };

    log('hooked com.android.internal.policy.PhoneWindow.setFlags');
}

/* -------------------------------------------------------------------------
 * 2) 清理 Activity 当前窗口
 * ------------------------------------------------------------------------- */
function clearActivityWindow(activity, reason) {
    if (activity === null || activity === undefined) return;
    try {
        var window = activity.getWindow();
        if (window === null) return;
        window.clearFlags(FLAG_SECURE);
        stat.cleared++;
        if (stat.cleared <= 30) {
            log('cleared FLAG_SECURE via ' + reason + ' on ' +
                Java.str(activity.getClass().getName()));
        }
    } catch (e) {
        log('clear window failed (' + reason + '): ' + e);
    }
}

function installActivityHooks() {
    var Activity = Java.use('android.app.Activity');

    Activity.onCreate.overload('android.os.Bundle').implementation = function (bundle) {
        var ret = Java.original();
        stat.activities++;
        clearActivityWindow(this, 'onCreate');
        return ret;
    };

    Activity.onResume.implementation = function () {
        var ret = Java.original();
        stat.activities++;
        clearActivityWindow(this, 'onResume');
        return ret;
    };

    Activity.onWindowFocusChanged.overload('boolean').implementation = function (hasFocus) {
        var ret = Java.original();
        if (hasFocus) {
            clearActivityWindow(this, 'onWindowFocusChanged');
        }
        return ret;
    };

    log('hooked Activity.onCreate / onResume / onWindowFocusChanged');
}

/* -------------------------------------------------------------------------
 * 3) 安装
 * ------------------------------------------------------------------------- */
log('script ready pid=' + Process.id);
safeInstall('PhoneWindow.setFlags', installPhoneWindowHook);
safeInstall('Activity lifecycle', installActivityHooks);

rpc.exports.status = function () {
    return {
        pid: Process.id,
        setFlags: stat.setFlags,
        cleared: stat.cleared,
        activities: stat.activities,
        installed: stat.installed,
        failed: stat.failed
    };
};

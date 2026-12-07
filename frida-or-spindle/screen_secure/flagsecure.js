'use strict';

/*
 * flagsecure.js -- educational demo: strip FLAG_SECURE at runtime.
 *
 * Target: our own demo app (com.example.flagsecuredemo), NOT a third-party
 * banking/financial app.
 *
 * Run:
 *   frida -U <pid> -l hooks/flagsecure.js
 *   python tools/run-hook.py --seconds 30
 *
 * How it works:
 *   - PhoneWindow is the real implementation of android.view.Window. Its
 *     setFlags() is the single choke point used by addFlags(), clearFlags()
 *     and setFlags().
 *   - We remove bit 0x2000 (FLAG_SECURE) and force it into the update mask, so
 *     the framework actively clears the bit and performs a relayout.
 *   - Only PhoneWindow.setFlags is hooked. Hooking android.view.Window as well
 *     would recurse: the base method virtually dispatches back into the
 *     PhoneWindow override (and therefore back into our hook).
 */

const FLAG_SECURE = 0x00002000;
const PREFIX = '[flagsecure]';

// ---------------------------------------------------------------------------
// Frida 17 no longer bundles the Java bridge in GumJS. The CLI serves it on
// demand via send({type:'frida:load-bridge'}) / recv('frida:bridge-loaded').
// Install the same lazy global here so this script also works with the Python
// API (tools/run-hook.py answers the request).
// ---------------------------------------------------------------------------
function loadBridge(name) {
    send({ type: 'frida:load-bridge', name: name });
    let bridge = null;
    recv('frida:bridge-loaded', function (message) {
        const code = '(function () { ' + message.source +
            '\nObject.defineProperty(globalThis, ' + JSON.stringify(name) + ', { value: bridge });\n' +
            'return bridge;\n})()';
        bridge = Script.evaluate('/frida/bridges/' + message.filename, code);
    }).wait();
    return bridge;
}

if (typeof Java === 'undefined') {
    Object.defineProperty(globalThis, 'Java', {
        enumerable: true,
        configurable: true,
        get() {
            return loadBridge('java');
        }
    });
}

function hex(value) {
    return '0x' + (value >>> 0).toString(16);
}

Java.perform(function () {
    console.log(PREFIX, 'Java bridge ready');

    try {
        const PhoneWindow = Java.use('com.android.internal.policy.PhoneWindow');
        const originalSetFlags = PhoneWindow.setFlags.overload('int', 'int');

        PhoneWindow.setFlags.implementation = function (flags, mask) {
            const stripped = flags & ~FLAG_SECURE;
            const newMask = mask | FLAG_SECURE;
            console.log(PREFIX, 'setFlags(' + hex(flags) + ', ' + hex(mask) +
                ') -> flags=' + hex(stripped) + ' mask=' + hex(newMask));
            return originalSetFlags.call(this, stripped, newMask);
        };
        console.log(PREFIX, 'hooked com.android.internal.policy.PhoneWindow.setFlags');
    } catch (e) {
        console.log(PREFIX, 'failed to hook PhoneWindow.setFlags:', e.message);
    }

    // Clear the flag on windows created before the hook was installed.
    // clearFlags() goes through the hooked setFlags() above.
    setTimeout(function () {
        Java.perform(function () {
            Java.choose('android.app.Activity', {
                onMatch: function (activity) {
                    const name = activity.getClass().getName();
                    const window = activity.getWindow();
                    // Window flag changes must run on the UI thread.
                    Java.scheduleOnMainThread(function () {
                        try {
                            window.clearFlags(FLAG_SECURE);
                            console.log(PREFIX, 'cleared existing window of', name);
                        } catch (e) {
                            console.log(PREFIX, 'clear existing window failed:', e.message);
                        }
                    });
                },
                onComplete: function () {
                    console.log(PREFIX, 'existing activity scan complete');
                }
            });
        });
    }, 500);
});

// GLaDOS Web Console - Production-safe browser logging policy.
(function (global) {
    'use strict';

    const diagnosticFlag = 'glados_diagnostics';

    function diagnosticsEnabled() {
        try {
            return global.localStorage.getItem(diagnosticFlag) === 'true';
        } catch (error) {
            return false;
        }
    }

    function write(level, args) {
        const target = global.console;
        if (!target || typeof target[level] !== 'function') return;
        target[level]('[GLaDOS]', ...args);
    }

    global.GLaDOSLogger = Object.freeze({
        debug: function (...args) {
            if (diagnosticsEnabled()) write('debug', args);
        },
        info: function (...args) {
            if (diagnosticsEnabled()) write('info', args);
        },
        warn: function (...args) {
            write('warn', args);
        },
        error: function (...args) {
            write('error', args);
        },
        setDiagnosticsEnabled: function (enabled) {
            try {
                if (enabled) {
                    global.localStorage.setItem(diagnosticFlag, 'true');
                } else {
                    global.localStorage.removeItem(diagnosticFlag);
                }
            } catch (error) {
                write('warn', ['Unable to persist diagnostics preference', error]);
            }
        }
    });
})(window);

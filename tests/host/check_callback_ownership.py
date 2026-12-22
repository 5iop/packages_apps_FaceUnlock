#!/usr/bin/env python3
"""Source wiring guards, NOT Android callback race tests or a Kotlin compilation check."""
from pathlib import Path

source = (Path(__file__).resolve().parents[2] / 'src/co/aospa/sense/SenseService.kt').read_text()
assert 'val receiver: ISenseServiceReceiver?' in source
assert 'if (isCurrentRequest(context)) context.receiver else null' in source
assert 'private fun createAvailabilityCallback(context: RequestContext)' in source
assert 'mActiveAuthContext !== context' in source
assert 'cameraId.toIntOrNull()' in source
assert 'mCameraCallbackRegistered' not in source
assert 'Thread.sleep(' not in source
start = source.index('    private fun newRequest(')
end = source.index('    private fun isCurrentRequest(', start)
assert 'mIsAuthenticated = false' in source[start:end]
assert 'unregisterCameraAvailabilityCallback()' in source[start:end]
start = source.index('    private fun onAuthenticated(')
assert 'if (!isCurrentRequest(context, "onAuthenticated")) return' in source[start:start+200]
print('PASS: callback ownership source wiring guards (not runtime race tests)')

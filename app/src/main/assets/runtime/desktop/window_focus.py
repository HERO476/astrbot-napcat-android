#!/usr/bin/python3
"""Map/raise and focus a guest X11 window using libX11 via ctypes (no extra packages)."""
import ctypes
import sys


def main():
    if len(sys.argv) != 2:
        raise SystemExit("Usage: window_focus.py WINDOW_ID")
    try:
        window = int(sys.argv[1], 0)
    except ValueError:
        raise SystemExit("Invalid window id")
    x11 = ctypes.CDLL("libX11.so.6")
    x11.XOpenDisplay.argtypes = [ctypes.c_char_p]
    x11.XOpenDisplay.restype = ctypes.c_void_p
    display = x11.XOpenDisplay(None)
    if not display:
        raise SystemExit("Cannot open DISPLAY")
    errors = []

    def on_error(_display, _event):
        errors.append("XError")
        return 0

    handler_type = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
    handler = handler_type(on_error)
    x11.XSetErrorHandler.argtypes = [handler_type]
    x11.XSetErrorHandler.restype = ctypes.c_void_p
    x11.XMapRaised.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    x11.XRaiseWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    x11.XSetInputFocus.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
    x11.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
    x11.XCloseDisplay.argtypes = [ctypes.c_void_p]
    status = 0
    try:
        x11.XSetErrorHandler(handler)
        # Map/raise first and flush before focusing; focusing an unmapped window causes BadMatch.
        x11.XMapRaised(display, window)
        x11.XRaiseWindow(display, window)
        x11.XSync(display, 0)
        if errors:
            print("window map/raise failed: %s" % sys.argv[1])
            status = 1
        else:
            # RevertToParent = 2, CurrentTime = 0
            x11.XSetInputFocus(display, window, 2, 0)
            x11.XSync(display, 0)
            if errors:
                print("window focus failed (may be unmapped): %s" % sys.argv[1])
                status = 1
            else:
                print("window mapped, raised and focused: %s" % sys.argv[1])
    finally:
        x11.XCloseDisplay(display)
    return status


if __name__ == "__main__":
    sys.exit(main())

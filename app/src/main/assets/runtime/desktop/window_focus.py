#!/usr/bin/python3
"""Raise, map and focus a guest X11 window using libX11 via ctypes (no extra packages)."""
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
    try:
        x11.XRaiseWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
        x11.XMapRaised.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
        x11.XSetInputFocus.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
        x11.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
        x11.XRaiseWindow(display, window)
        x11.XMapRaised(display, window)
        # RevertToParent = 2, CurrentTime = 0
        x11.XSetInputFocus(display, window, 2, 0)
        x11.XSync(display, 0)
        print("window raised, mapped and focused: %s" % sys.argv[1])
    finally:
        x11.XCloseDisplay.argtypes = [ctypes.c_void_p]
        x11.XCloseDisplay(display)


if __name__ == "__main__":
    main()

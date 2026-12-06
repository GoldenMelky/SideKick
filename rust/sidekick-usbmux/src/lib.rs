//! Userspace Apple usbmux multiplexer.
//!
//! Speaks the usbmux wire protocol (v1/v2 framing, VERSION/SETUP handshake,
//! TCP-in-mux connections) directly over `USBDEVFS` ioctls on a file descriptor
//! obtained from Android's `UsbDeviceConnection`. No usbmuxd daemon involved.
//!
//! The protocol facts implemented here were verified against the usbmuxd C
//! source (host side, `src/device.c` + `src/usb.c`) and cross-checked against
//! an independent raw implementation; see `docs/PROGRESS.md` (M1 research).
//!
//! Implementation lands in the next commit; this stub keeps the workspace
//! build green.

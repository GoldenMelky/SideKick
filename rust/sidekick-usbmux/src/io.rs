//! Raw `USBDEVFS` bulk I/O on a file descriptor obtained from Android's
//! `UsbDeviceConnection.getFileDescriptor()`.
//!
//! This is deliberately tiny and synchronous: it issues `USBDEVFS_BULK` ioctls
//! (the same primitive libusb's usbfs backend uses) and nothing else. No libusb,
//! no usbmuxd. The fd, the two bulk endpoint addresses and the endpoint's
//! `wMaxPacketSize` are supplied by the Kotlin `UsbBridge`, which has already
//! located the Apple interface (class `0xFF`, subclass `0xFE`, protocol `2`) and
//! claimed it.
//!
//! # Return-value semantics (verified against `drivers/usb/core/devio.c`)
//!
//! `do_proc_bulk` returns the *actual* number of bytes transferred on success
//! (`ret = i < 0 ? i : len2`); short reads are normal on bulk IN and are signalled
//! by a return value `< len`, not by an error. On failure it returns a negative
//! errno. Confirmed by the merged kernel-documentation patch and by reading
//! `do_proc_bulk` directly.
//!
//! # Zero-length packets (verified against `do_proc_bulk`)
//!
//! `do_proc_bulk` calls `usb_bulk_msg` **without** `URB_ZERO_PACKET`, so
//! `USBDEVFS_BULK` never appends a ZLP automatically. usbmuxd therefore sends an
//! explicit zero-length OUT transfer whenever a transfer length is an exact
//! multiple of `wMaxPacketSize` (see `usb.c` "Send ZLP"). We replicate that: after
//! a boundary-aligned OUT write we issue a second 0-byte OUT transfer. (For the
//! length-prefixed mux protocol this is a safety measure rather than a strict
//! requirement, but it matches proven usbmuxd behaviour.)
//!
//! For OUT the kernel only does `copy_from_user` (reads our buffer), so a const
//! pointer cast to `*mut` is sound and avoids copying.

use std::io;
use std::os::unix::io::RawFd;
use std::ptr;

use libc::ioctl;

use crate::framing::USB_PACKET_SIZE;

/// `struct usbdevfs_bulktransfer` (see `<linux/usbdevice_fs.h>`).
///
/// Layout must match the kernel's C struct: three `u32` fields followed by a
/// pointer. On 64-bit Android this is 24 bytes (4+4+4 + 4 padding + 8).
#[repr(C)]
struct UsbDevFsBulkTransfer {
    ep: u32,
    len: u32,
    timeout: u32,
    data: *mut std::ffi::c_void,
}

/// `_IOC` bit layout (Linux `<linux/ioctl.h>`).
const IOC_NRBITS: u32 = 8;
const IOC_TYPEBITS: u32 = 8;
const IOC_SIZEBITS: u32 = 14;
const IOC_DIRBITS: u32 = 2;

const IOC_NRMASK: u32 = (1 << IOC_NRBITS) - 1;
const IOC_TYPEMASK: u32 = (1 << IOC_TYPEBITS) - 1;
const IOC_SIZEMASK: u32 = (1 << IOC_SIZEBITS) - 1;
const IOC_DIRMASK: u32 = (1 << IOC_DIRBITS) - 1;

const IOC_NRSHIFT: u32 = 0;
const IOC_TYPESHIFT: u32 = IOC_NRSHIFT + IOC_NRBITS;
const IOC_SIZESHIFT: u32 = IOC_TYPESHIFT + IOC_TYPEBITS;
const IOC_DIRSHIFT: u32 = IOC_SIZESHIFT + IOC_SIZEBITS;

const IOC_WRITE: u32 = 1;
const IOC_READ: u32 = 2;

/// Compute an `_IOC` number the same way the kernel/libc macro does. Each field
/// is masked to its bit width, exactly like the kernel's `_IOC` macro.
const fn ioc(dir: u32, ty: u8, nr: u8, size: usize) -> u64 {
    ((dir as u64 & IOC_DIRMASK as u64) << IOC_DIRSHIFT)
        | ((size as u64 & IOC_SIZEMASK as u64) << IOC_SIZESHIFT)
        | ((ty as u64 & IOC_TYPEMASK as u64) << IOC_TYPESHIFT)
        | ((nr as u64 & IOC_NRMASK as u64) << IOC_NRSHIFT)
}

/// `USBDEVFS_BULK` = `_IOWR('U', 2, struct usbdevfs_bulktransfer)`.
fn usbdevfs_bulk() -> u64 {
    ioc(
        IOC_READ | IOC_WRITE,
        b'U',
        2,
        std::mem::size_of::<UsbDevFsBulkTransfer>(),
    )
}

/// Endpoints and geometry needed to talk to the device's usbmux interface.
#[derive(Debug, Clone, Copy)]
pub struct UsbEndpoints {
    /// Bulk IN endpoint address (device -> host), e.g. `0x81`.
    pub ep_in: u32,
    /// Bulk OUT endpoint address (host -> device), e.g. `0x01`.
    pub ep_out: u32,
    /// `wMaxPacketSize` of the bulk endpoints (Apple usbmux uses 512).
    pub max_packet_size: u32,
}

impl UsbEndpoints {
    /// Convenience constructor using the Apple usbmux constant (512).
    pub fn apple(ep_in: u32, ep_out: u32) -> Self {
        UsbEndpoints {
            ep_in,
            ep_out,
            max_packet_size: USB_PACKET_SIZE,
        }
    }
}

/// A bulk-I/O handle bound to an open device fd.
///
/// The fd is *not* owned: the Kotlin side owns the `UsbDeviceConnection` and
/// closes the fd. `FdBulkIo` must not outlive the connection. Reading and writing
/// use different endpoints, so concurrent `read`/`write` from separate threads is
/// safe at the kernel level; callers that issue writes from multiple threads
/// should serialise them (see [`MuxDevice`](crate::device::MuxDevice), which
/// guards OUT with a mutex).
#[derive(Debug)]
pub struct FdBulkIo {
    fd: RawFd,
    ep_in: u32,
    ep_out: u32,
    max_packet_size: u32,
}

impl FdBulkIo {
    pub fn new(fd: RawFd, endpoints: UsbEndpoints) -> Self {
        FdBulkIo {
            fd,
            ep_in: endpoints.ep_in,
            ep_out: endpoints.ep_out,
            max_packet_size: endpoints.max_packet_size,
        }
    }

    pub fn fd(&self) -> RawFd {
        self.fd
    }

    pub fn max_packet_size(&self) -> u32 {
        self.max_packet_size
    }

    /// Issue one `USBDEVFS_BULK` transfer on endpoint `ep`.
    ///
    /// `ptr`/`len` describe the data buffer. For IN the kernel writes into it; for
    /// OUT it only reads from it. Returns the actual number of bytes transferred.
    fn bulk(&self, ep: u32, ptr: *mut std::ffi::c_void, len: u32, timeout_ms: u32) -> io::Result<usize> {
        let mut xfer = UsbDevFsBulkTransfer {
            ep,
            len,
            timeout: timeout_ms,
            data: ptr,
        };
        // The ioctl request type is platform-dependent: `c_ulong` on
        // glibc/musl, `c_int` on Bionic (whose `ioctl` historically takes
        // `int`). `libc::Ioctl` is the portable alias; the USBDEVFS_BULK
        // number (0xC0185502) fits in 32 bits, so the `as` cast preserves
        // the bit pattern on every target.
        let ret = unsafe { ioctl(self.fd, usbdevfs_bulk() as libc::Ioctl, &mut xfer) };
        if ret < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(ret as usize)
    }

    /// Read up to `buf.len()` bytes from the bulk IN endpoint (blocks up to
    /// `timeout_ms`). Returns the number of bytes read; this may be `< buf.len()`
    /// (a normal short transfer on bulk IN).
    pub fn read_in(&self, buf: &mut [u8], timeout_ms: u32) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        self.bulk(
            self.ep_in,
            buf.as_mut_ptr() as *mut std::ffi::c_void,
            buf.len() as u32,
            timeout_ms,
        )
    }

    /// Write `buf` to the bulk OUT endpoint.
    ///
    /// Appends a zero-length OUT transfer when `buf.len()` is an exact multiple of
    /// `wMaxPacketSize` (and non-empty), matching usbmuxd's ZLP behaviour.
    pub fn write_out(&self, buf: &[u8], timeout_ms: u32) -> io::Result<()> {
        // OUT: the kernel only reads our buffer, so the const pointer cast is safe.
        let written = self.bulk(
            self.ep_out,
            buf.as_ptr() as *mut std::ffi::c_void,
            buf.len() as u32,
            timeout_ms,
        )?;
        if written != buf.len() {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "usbmux bulk OUT short write",
            ));
        }
        if !buf.is_empty() && (buf.len() as u32).is_multiple_of(self.max_packet_size) {
            // Zero-length packet to disambiguate the end of a boundary-aligned
            // transfer (usbmuxd `usb.c`: "Send ZLP").
            self.bulk(self.ep_out, ptr::null_mut(), 0, timeout_ms)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn usbdevfs_bulk_ioctl_number_matches_kernel() {
        // _IOWR('U', 2, struct usbdevfs_bulktransfer) on 64-bit == 0xC0185502:
        // size_of struct == 24 (0x18), dir _IOWR == 3 (0xC0000000), type 'U'
        // (0x55), nr 2.
        let n = usbdevfs_bulk();
        assert_eq!(std::mem::size_of::<UsbDevFsBulkTransfer>(), 24);
        assert_eq!(n, 0xC018_5502, "USBDEVFS_BULK ioctl number mismatch");
    }

    #[test]
    fn ioc_macro_layout_is_self_consistent() {
        // Sanity: decoding our own encoding round-trips the fields.
        let n = ioc(IOC_READ | IOC_WRITE, b'U', 2, 24);
        let dir = (n >> IOC_DIRSHIFT) & IOC_DIRMASK as u64;
        let size = (n >> IOC_SIZESHIFT) & IOC_SIZEMASK as u64;
        let ty = (n >> IOC_TYPESHIFT) & IOC_TYPEMASK as u64;
        let nr = (n >> IOC_NRSHIFT) & IOC_NRMASK as u64;
        assert_eq!(dir, (IOC_READ | IOC_WRITE) as u64);
        assert_eq!(size, 24);
        assert_eq!(ty, b'U' as u64);
        assert_eq!(nr, 2);
    }
}
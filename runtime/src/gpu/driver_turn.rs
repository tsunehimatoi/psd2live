//! Lets the OpenGL and Vulkan hardware tests use the driver one at a time.
//!
//! NVIDIA's Windows driver (seen with 621.01) serves both APIs from one DLL and can deadlock
//! inside it when one thread destroys a Vulkan device while another uses OpenGL. An OpenGL thread
//! that is only exiting is enough: Windows holds the loader lock while the DLL cleans up after it,
//! the cleanup waits for a lock that the Vulkan side apparently holds, and the Vulkan side waits
//! for a new thread, which cannot start without the loader lock. It happens without any runtime
//! code, so the tests have to keep apart.

#[cfg(target_os = "windows")]
use std::{
    ffi::c_void,
    os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle},
    sync::{Mutex, MutexGuard, PoisonError},
};

#[cfg(target_os = "windows")]
#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn GetCurrentThreadId() -> u32;
    fn OpenThread(dwDesiredAccess: u32, bInheritHandle: i32, dwThreadId: u32) -> *mut c_void;
    fn WaitForSingleObject(hHandle: *mut c_void, dwMilliseconds: u32) -> u32;
}

/// Id and handle of the thread that had the latest turn.
#[cfg(target_os = "windows")]
static LAST_THREAD: Mutex<Option<(u32, OwnedHandle)>> = Mutex::new(None);

/// A test's turn with the driver. Take it before creating a context or a device.
#[must_use]
pub(crate) struct DriverTurn {
    #[cfg(target_os = "windows")]
    _last_thread: MutexGuard<'static, Option<(u32, OwnedHandle)>>,
}

impl DriverTurn {
    /// Waits for the previous test to finish and for its thread to exit.
    #[cfg(target_os = "windows")]
    pub(crate) fn take() -> Self {
        const SYNCHRONIZE: u32 = 0x0010_0000;
        const INFINITE: u32 = u32::MAX;
        const WAIT_OBJECT_0: u32 = 0;

        let mut last_thread = LAST_THREAD.lock().unwrap_or_else(PoisonError::into_inner);
        unsafe {
            let id = GetCurrentThreadId();
            if let Some((last_id, handle)) = last_thread.take() {
                // libtest runs a test on its own thread when it cannot start another one.
                if last_id != id {
                    let waited = WaitForSingleObject(handle.as_raw_handle(), INFINITE);
                    assert_eq!(waited, WAIT_OBJECT_0, "the previous test's thread");
                }
            }
            let handle = OpenThread(SYNCHRONIZE, 0, id);
            assert!(!handle.is_null(), "OpenThread failed");
            *last_thread = Some((id, OwnedHandle::from_raw_handle(handle)));
        }
        Self {
            _last_thread: last_thread,
        }
    }

    #[cfg(not(target_os = "windows"))]
    pub(crate) fn take() -> Self {
        Self {}
    }
}

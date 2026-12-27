//! Single-pass compatibility precheck for the JVM translator. The host builds
//! this index once from the same marker list used by the JS fallback.
#![no_std]

use core::ptr::addr_of_mut;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! {
    core::arch::wasm32::unreachable()
}

const SRG: u8 = 4;
const SLOT_LEN: usize = 64;

#[repr(C)]
struct Arena {
    prefix: [u8; 65536],
    slots: [[u8; SLOT_LEN]; 64],
    bytes: [u8; 65536],
}

static mut ARENA: Arena = Arena {
    prefix: [0; 65536],
    slots: [[0; SLOT_LEN]; 64],
    bytes: [0; 65536],
};

#[no_mangle]
pub extern "C" fn base() -> *mut u8 {
    addr_of_mut!(ARENA).cast()
}

// Return zero for a miss, one for a normal remap, or four for an SRG remap.
// When SRG mapping is enabled, keep scanning after a normal marker since an
// SRG hit changes which name mappings are applied to the constant pool.
#[no_mangle]
pub extern "C" fn scan(len: usize, mask: u8) -> u8 {
    // SAFETY: private, single-threaded Wasm instance with no imports. JS can
    // only write to the arena before or after this synchronous call.
    let arena = unsafe { &*core::ptr::addr_of!(ARENA) };
    let bytes = &arena.bytes[..len];
    let mut found = 0;
    for i in 0..len.saturating_sub(1) {
        let prefix = u16::from_le_bytes([bytes[i], bytes[i + 1]]);
        let mut index = arena.prefix[prefix as usize];
        while index != 0 {
            let slot = &arena.slots[index as usize];
            let flag = slot[1];
            let end = i + slot[2] as usize;
            if flag & mask != 0 && end <= len {
                let mut j = i + 2;
                while j < end && bytes[j] == slot[j - i + 1] {
                    j += 1;
                }
                if j == end {
                    if flag == SRG {
                        return SRG;
                    }
                    if mask & SRG == 0 {
                        return 1;
                    }
                    found = 1;
                }
            }
            index = slot[0];
        }
    }
    found
}

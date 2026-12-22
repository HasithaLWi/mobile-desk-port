pub mod decoder;
pub mod encoder;
pub mod game_engine;
pub mod keymap;
pub mod scrcpy;
pub mod viewport;

pub use decoder::{
    decode_video_payload_to_nv12, i420_to_nv12, new_live_video_slot, rgb_to_nv12, LiveVideoSlot,
    VideoDecoder,
};
pub use encoder::{fit_even_dimensions, H264DesktopEncoder};
pub use game_engine::GameInputEngine;
pub use keymap::{
    default_keymaps_dir, delete_profile_from_dir, load_profiles_from_dir, sanitize_profile_id,
    save_profile_to_dir, GameInputBackend, GameToggleKey, KeymapProfile, MouseLookBinding,
    NormPoint, TapKeyBinding, WasdPadBinding,
};
pub use viewport::{
    fit_aspect_rect, map_point_to_video, Nv12Frame, RectF, ViewportConfig, NV12_SHADER_WGSL,
};

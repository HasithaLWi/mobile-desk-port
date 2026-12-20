# DeskBridge Windows Virtual Camera & Audio Drivers

- **`common/deskbridge_video_shm.h`**: C++ shared-memory ABI (`Local\DeskBridgeVideoV1`, NV12, 40-byte header) matching `bridge_win_native::av::SharedVideoHeader`.
- **Windows 10 Virtual Webcam (Build 19045+):** Register a 64-bit DirectShow Source Filter COM DLL (e.g., `Softcam` / `UnityCapture` architecture) reading `Local\DeskBridgeVideoV1`.
- **Windows 11 Virtual Webcam (Build 22000+):** Register a user-mode `MFCreateVirtualCamera` COM Media Source DLL in `HKLM` pointing to `Program Files\DeskBridge\`.
- **Windows 10 & 11 Virtual Microphone:** Consume pre-signed, MIT-licensed [`VirtualDrivers/Virtual-Audio-Driver`](https://github.com/VirtualDrivers/Virtual-Audio-Driver) (SignPath Foundation signed) or VB-Cable, fed via WASAPI from `AudioJitterBuffer`.

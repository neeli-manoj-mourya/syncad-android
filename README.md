# CineSync AD

A minimal Android app scaffold for ad-to-content sync experiments.

## Stack
- Kotlin + Jetpack Compose
- MVVM presentation layer
- Kotlin Coroutines and StateFlow
- ExoPlayer (Media3) playback

## Implemented Features
- Requests microphone permission at runtime
- Downloads sample assets from GitHub into app-specific internal storage
- Basic controls: Download Assets, Start Sync, Stop
- Live sync status text
- Live current movie/playback timestamp text

## Architecture
- `MainActivity` hosts Compose UI and permission gate
- `MainViewModel` coordinates UI state and app actions
- `AudioPlaybackManager` handles ExoPlayer playback and timestamp updates
- `AudioSyncManager` handles microphone capture loop and placeholder sync pipeline
- `GitHubDownloadManager` downloads media/metadata assets

This structure is prepared to plug in a real audio fingerprint matching engine later.

## Quick Run
```powershell
.\gradlew.bat test
.\gradlew.bat assembleDebug
```


# Camera App

Android camera application.

## Build
Pushes to `main` automatically build a signed release APK. The APK is published in GitHub Releases and as a GitHub Actions artifact.

## Shared video library
The app reads public MP4/M4V/MOV/WEBM assets from the `Camera Videos` GitHub Release and downloads them to each device for offline playback.

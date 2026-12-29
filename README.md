# Camera App

Native Android camera app for recording short MP4 clips and backing them up to Google Drive and/or the public GitHub video library.

## Features
- CameraX video recording with automatic three-minute clip rotation.
- Front/back camera switching, flash, tap-to-focus, horizontal-swipe zoom and vertical-swipe exposure adjustment.
- Saves a local copy under `Documents/Camera`.
- Background upload queue for Google Drive and GitHub Releases.
- Browse and play videos from Phone Documents, Google Drive, and the shared GitHub library.
- Signed release APK is built automatically on pushes to `main` and published in GitHub Releases.

## Build
GitHub Actions builds the signed release APK using the repository's Android signing secrets.

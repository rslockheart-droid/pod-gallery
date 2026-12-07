# POD Gallery Module

Offline photo gallery for Android, sibling to POD 042. Reads photos from the phone only; no internet permission.

- **App ID:** `app.podgallery.android` (never change it).
- **Signing key:** `keystore/pod042-release.jks` (alias `pod042`), the same key as POD 042. Its password is the repository secret `POD_KEY_PASSWORD`. Never commit the password.
- **Building:** every push to `main` runs "Build POD Gallery APK" and publishes `PODGallery.apk` on the Releases page. Install each APK over the previous one; never uninstall first.
- **Stage 1 (this build):** timeline, folders, full-screen viewer, wave month scrubber, haptics, problem log (long-press the top-right square for Tools and the background choice).
- **Later stages:** metadata filters, quick folders with real file moves, colour groups.

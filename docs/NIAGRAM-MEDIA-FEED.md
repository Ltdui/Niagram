# Niagram Media Feed

Branch: feature/media-feed-privacy-ci. Upstream default branch is unchanged.

- Chat list entry opens a vertically snapping feed of photos and videos returned by Telegram search in joined groups and channels. Source filters use currently loaded joined chats. Requests use bounded batches and per-chat pagination; batches are date ordered, not globally sorted across all chats.
- Feed video is muted by default, uses one player, and is stopped on leave. Wi-Fi-only autoplay is on by default. Data saver disables autoplay and offscreen prefetch and requests smaller thumbnails and pages. Manual play can use mobile data.
- Reactions use the original chat. Channel comments use Telegram's existing discussion flow; sharing uses Telegram's share sheet and saving uses the existing media viewer. No download or share action is offered for rejected/locked/protected content. Device and live Telegram behavior still need verification.
- Firebase Analytics and Crashlytics removed. Configure the fork's own Firebase app to enable FCM; UnifiedPush and in-app notifications remain available. FCM delivery is not guaranteed by signing or compiling the APK and must be tested.
- The APK application ID is top.nkbe.niagram.mediafeed. On the login screen use ⋮ → Custom API and a developer-owned API ID/hash from https://my.telegram.org/apps. The hash is protected with Android Keystore; no build credentials are bundled. CI tester signatures rotate; a tester build is not a stable upgrade path.
- Two standalone JUnit tests cover autoplay/Wi-Fi/data-saver policy and exact source filtering. No device or live login result has been obtained.

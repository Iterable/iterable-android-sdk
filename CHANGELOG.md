# Change Log 
All notable changes to this project will be documented in this file.
This project adheres to [Semantic Versioning](http://semver.org/).

## [Unreleased]

### Added
- Added `IterableNetworkRetryPolicy`, `IterableConfig.Builder.setNetworkRetryPolicy()` and `IterableConfig.getNetworkRetryPolicy()` to configure and read retries for API requests that fail with a server error (5xx), a connection error or a timeout. The policy only takes effect once enabled; when it is not enabled (the default), the SDK's existing request retry behaviour is unchanged. Once enabled, the defaults are 5 attempts, a fixed 2 second interval and a 60 second total deadline.
- The opt-in network retry policy now applies to online requests when the project's remote `autoRetry` is on. It retries server errors (5xx), timeouts, DNS failures, connection failures, dropped connections (an EOF or socket error, including one reported as the cause of another I/O error), and TLS failures caused by a socket reset or a closed connection, up to the policy's total attempts with a fixed interval, until the deadline. A POST request, like a tracked event or purchase, is only retried for a connection error or a timeout if it failed before it was sent, for example on a DNS failure, a refused connection or a connect timeout. A POST that times out or loses its connection after it was sent isn't retried, since the server may already have it. A POST that gets a server error (5xx) is still retried. 429, other 4xx, invalid-URL failures, other TLS and I/O errors, and responses with a 2xx status are not retried. With the policy enabled (`retryEnabled` and the remote `autoRetry`), a stored offline request that gets a failed 2xx response is deleted instead of re-sent.
- Added the typed failure classes `IterableResponseObject.Failure`, `RetriableFailure` and `TerminalFailure`, the `IterableResponseObject.Category` enum, and `IterableHelper.FailureResultHandler`, a `FailureHandler` whose `onFailureResult(IterableResponseObject.Failure)` receives typed failures. Pass one anywhere a `FailureHandler` is accepted, for example `IterableHelper.FailureResultHandler { failure -> ... }` in Kotlin or `(IterableHelper.FailureResultHandler) failure -> ...` in Java. `FailureHandler` itself is unchanged: other failure handlers, including lambdas and Mockito mocks, are called exactly as before, with `onFailure(String, JSONObject)`. A `FailureResultHandler` gets exactly one call per failure, to `onFailureResult`. A failure carries the reason, the HTTP status code, the response JSON, the response `code` and a `Category`; a `TerminalFailure` also has `isRetriesExhausted()`. New `Category` values may be added later, so keep an `else` or `default` branch.
- A `FailureResultHandler` passed to an online API request now receives these typed failures. A `TerminalFailure` means the SDK won't send the request again; `isRetriesExhausted()` is true when it gave up after using all its retries, either under the network retry policy or under the existing server error (5xx) retries. A JWT 401 is a `RetriableFailure` with the `AUTH` category: the SDK refreshes the token and may re-send the request, but the re-send isn't guaranteed, for example while auth retries are paused.
- A `FailureResultHandler` also receives typed failures for requests stored by offline mode, for failures the SDK finds before sending, and when passed to `setEmail` or `setUserId`, including for the push registration those calls start. A stored request reports only its first failure: a `RetriableFailure` if the SDK keeps it queued or the failure is a JWT 401, otherwise a `TerminalFailure`. After a JWT 401 the SDK may re-send the request once it has a new token, but the re-send isn't guaranteed, for example when a token refresh is already scheduled or the app has no `authHandler`. A stored request the SDK can't read is a `TerminalFailure` with the `SDK` category and no HTTP status code. So is a failure the SDK finds before sending and reports to the failure handler: `setEmail` or `setUserId` with JWT auth and no token, `updateEmail` before a user is set, `inAppConsume` with a message ID it can't find, and the in-app manager's `setRead` and `removeMessage` before the SDK is initialized. Calls that skip the request without calling either handler, such as `getEmbeddedMessages` or `inAppConsume` with a message before the SDK is initialized or has a user, still call neither. A failed merge of unknown user data into the new user also reaches a `FailureResultHandler` as a `TerminalFailure` with the `SDK` category and no HTTP status code, for now.

### Changed
- A remote configuration response without `autoRetry` now turns JWT auto retry off, like iOS. Previously Android kept the last saved value. With `autoRetry` off, a queued request that gets a JWT 401 is removed from the queue, as it was before auto retry was enabled. The SDK tries to re-send it after it gets a new token, but that re-send isn't guaranteed. An `autoRetry` that is not a boolean, such as a string or a number, keeps the saved value, also like iOS, and the strings `"true"` and `"false"` are no longer read as booleans. Unlike iOS, which ignores the whole response if `offlineMode` is missing or either field has the wrong type, Android applies each field on its own.
- With the network retry policy enabled and the project's remote `autoRetry` on, a stored offline request that gets a failed 2xx response (such as an empty or unparsable 200, or a 204) is now removed from the queue instead of being re-sent every 60 seconds, since the server already has it. 3.11.2 and iOS keep it. A stored offline request that stays queued after a 3xx, a code from 1 to 199 or of 600 or above, a -1, a dropped connection after it was sent, or a failure that isn't a network error (such as a TLS, I/O or JSON error, or the request being rejected by the executor) now logs at most one warning per request until the app restarts.
- With the network retry policy enabled and the project's remote `autoRetry` on, a stored offline request that gets a server error (5xx) or a connection error before it was sent is now retried at the policy's interval, up to its total attempts and within its deadline, one burst per request until the app restarts. The deadline starts at the first of these errors, and so does the count of attempts, so an earlier 429, 401 or other kept failure doesn't use them up. From then on every send counts, including one started early by a new event; a 429 or 401 doesn't. A retry that comes due after the deadline, for example at the end of a 429 wait or when a refreshed token arrives, is sent then, and the burst ends. So is a burst retry that fires after the deadline, for example when the device was asleep: it is sent once as a regular attempt, and the burst ends. After that the request stays queued and is re-sent every 60 seconds as before. The SDK logs at most one warning per request until the app restarts, so a request that already logged one doesn't log another when its burst runs out. The retry count is kept in memory, so it starts again after an app restart or a logout.
- With the network retry policy enabled and the project's remote `autoRetry` on, a stored offline request that gets a 429 is no longer re-sent before its 60 second wait ends, for example when a new event is tracked or the app comes to the foreground. The held request stays first in the queue, so the requests behind it aren't sent ahead of it. This differs from iOS, which re-sends a request that got a 429 each time its queue runs.

### Fixed
- Since 3.7.0, on Android 8 to 11, if an image push arrived while the app had no default Iterable push channel yet, the SDK created the app's push notification channel at low importance, and with badges on even if the app set `iterable_notification_badging` to `false`. From then on, pushes with the default sound arrived silently, with no sound or heads-up banner; pushes with a custom sound (bundled or a remote sound URL) use their own channel and weren't affected. The short-lived notification Android shows while the SDK prepares an image push now uses its own low-importance channel, "Push notification processing", instead of the push channel. On Android 8 to 11 this channel appears in the app's notification settings and can be renamed or translated by overriding the `iterable_push_processing_channel_name` string. The push channel is now created at high importance. Devices that already have the push channel at low importance are not changed by this update. On Android 8 to 11 the short-lived notification now has its own low-importance channel, so it no longer follows the push channel's settings, for example it can show while the push channel is blocked and it doesn't play the push channel's sound. On Android 9 to 11 an image push also no longer raises a blocked or Minimum push channel to low importance.
- A remote configuration response without `offlineMode` no longer stops the SDK from reading `autoRetry`. Each field is now applied on its own, and a missing `offlineMode` keeps the saved value. If the remote configuration request fails, the saved values are kept, and an error response body is no longer read as a configuration.
- With unknown user activation on, `updateUser`, `track`, `updateCart`, `trackPurchase` and `registerDeviceToken` no longer throw a `NullPointerException` on the unknown user manager when called before `initialize` has set it up. This could happen while `initializeInBackground` was still running, including after its 5 second timeout, or while `initialize` was running on another thread. `updateCart`, `trackPurchase`, `registerDeviceToken` and the `track` overloads other than the four-argument one are queued while `initializeInBackground` runs, and the queue runs at its timeout. Called after the timeout, they threw. Queued calls that ran while `initialize` was still running hit the same exception, which the SDK caught and logged as an error. In that window, a call made before the SDK has loaded the stored user, or with no user set, is dropped and logged at warning level, which the default log level doesn't show. If `initialize` throws before it sets up the manager, a call with no user set is dropped the same way for the rest of the process. With visitor usage tracking on, the call is not saved for the unknown user, even if a stored user is loaded moments later. Unless `autoPushRegistration` is off, the SDK registers its FCM token again when a user logs in after initialization finishes, or, for a stored user, the next time the app comes to the foreground. Calls made once the stored user is loaded are sent as before.
- With offline mode on, scheduling a retry of a stored request now replaces the retry already pending. Previously the pending retries were never cancelled and could stack up.
- With offline mode on, a stored request the SDK can't read is now dropped, and the rest of the queue keeps processing. Its failure callback is called only if the request was queued in this app session and has a task ID. Previously it could crash the app or stop the offline queue.

## [3.11.3]

### Fixed
- A push tap now sends one push open (`trackPushOpen`), for every push type, whether the SDK is initialized before or after the tap ([#1106](https://github.com/Iterable/iterable-android-sdk/issues/1106)). Since 3.6.5, a push with no default action, an `openApp` push with no `customActionHandler`, or a push whose URL failed to open sent the open again on `initialize` and on every app foreground. These duplicate push open events stop. Apps that initialize after the tap, such as React Native apps or apps calling `initializeInBackground` after startup, sent the open with no API key and lost it, for deep links and for any push when no user was stored. These opens are now recovered: the SDK holds the open in memory until it has an API key and a user (email, userId or unknown user ID, which is enough on its own, as it is for `track`), and, if the app sets an `authHandler`, an auth token that hasn't expired. Each held tap sends its own open, even when two taps are for the same push, as they do once the SDK is ready. It sends held opens when `initialize` runs, when `setEmail` or `setUserId` logs the user in (JWT apps wait for the token), when the app comes to the foreground, or on the next push tap. Up to 10 opens are held, for up to 24 hours, and a held open is lost if the app process ends first. When it sends held opens, the SDK logs how many it sent and how many it dropped over the limit or after 24 hours. A held open is sent under the same user as other events sent at that moment, and its `createdAt` is the send time, not the tap time. In JWT apps that use unknown-user tracking, an open that is still held when the app calls `setUserId` is sent with the unknown user ID and the known user's JWT, like other events sent before the unknown user is merged into the known user, and the server may reject it. If the server accepts it, it stays on the unknown user's profile unless that profile is merged into the known user (`IterableIdentityResolution` `mergeOnUnknownToKnown`, on by default). With offline mode and auto retry on, a rejected open stays in the offline queue and holds back the events queued after it until the user logs out or another user logs in. This can already happen on earlier versions to other events sent before the merge. If the open is still held when the app calls `setEmail`, it is sent under the email instead. Push open counts change: they go up for apps that initialize late and drop for apps that had duplicates. If your app calls `trackPushOpen` itself as a workaround, remove that call, or each tap is counted twice.
- Once the SDK is initialized, a push action that it can't handle (no handler, or a URL that no `urlHandler` or activity opens) is no longer dispatched again on every app foreground. A tap after `initialize` dispatches it once. A tap before `initialize` dispatches it at the tap and again at `initialize`, so the handlers set in `initialize` can run, and it isn't retried after that. Previously the SDK retried a push action that it couldn't handle on each foreground. Each retry also restarted the 24-hour attribution window that `getAttributionInfo()` returns for that push, so apps that pass it to `trackPurchase` could keep attributing purchases to it.
- `IterableInAppManager.showMessage` no longer displays an in-app message whose expiration has passed. Automatic display and `getMessages()` already skipped expired messages, but an app that kept a message, or looked one up by ID (as the React Native SDK does), could still show it after it expired. `showMessage` doesn't mark the expired message as read or consume it, whatever the value of `consume`, and doesn't call the click callback. Since nothing is displayed, no in-app open, click, or close events are tracked for it; its delivery is still tracked when the message syncs. Automatic display also checks again after `onNewInApp` returns, because the handler can block (the React Native SDK waits up to 2 seconds for JavaScript), and if the first message expired in the meantime, or expires before the main thread gets to display it, starts a new display pass for the next one. That pass checks again whether auto display is paused. In the inbox's popup mode, tapping an expired message that is still in the list now shows nothing; the inbox still marks it as read.

## [3.11.2]

### Fixed
- On Android 12 (API 31) and later, if the image of a push notification fails to download, the SDK now tries the download once more when a network is available, and adds the image to the notification that is already showing ([#1109](https://github.com/Iterable/iterable-android-sdk/issues/1109)). This covers cases like Android blocking the app's network while the app is in the `rare` App Standby bucket. The notification is still shown right away without the image, as before, and adding the image doesn't make a second sound or vibration. The retry is skipped if the notification was dismissed, is more than 24 hours old, or the push has no message ID. On every Android version, the image download now gives up after 15 seconds without connecting or without receiving data, so a stalled download no longer holds back the notification. Thanks to [@konrad-journi](https://github.com/konrad-journi) for the report.
- `IterableInAppManager.showMessage` is now safe to call from any thread. Called off the main thread, it posts the display to the main thread instead of running it on the caller thread. Since 3.9.0, a host activity that is not a `FragmentActivity` (for example a Jetpack Compose `ComponentActivity`) uses the Dialog renderer, which crashed with `IllegalStateException: Method addObserver must be called on the main thread` when `showMessage` was called from a background thread, including the React Native bridge thread. Calls from the main thread still display synchronously. Called from another thread, the message's read and consumed state are updated after `showMessage` returns. Like iOS, display always happens on the main thread.

## [3.11.1]

### Fixed
- Push token registration, disable operations, Iterable deep-link redirects, and API requests now use dedicated SDK-owned executors instead of Android's process-wide `AsyncTask` queues. Push and deep-link work retain isolated serial lanes. Ordinary online API requests remain concurrent, while their automatic retries and offline immediate requests retain serial ordering; stored offline requests retain their own FIFO flow. Slow work in one flow no longer delays unrelated SDK operations, and client callbacks and attribution updates continue on the main thread.

## [3.11.0]
### Added
- `IterableConfig.Builder.setExpiringAuthTokenRefreshPeriod(double)` accepts fractional seconds, matching the iOS, React Native and Flutter SDKs. Previously Android only accepted whole seconds, so a value like `0.5` behaved differently here than on other platforms. The existing `Long` overload is deprecated but still works, so no code changes are required.
- `IterableDataRegion` now exposes stable cross-SDK identifiers and lookup helpers: `getRegionCode()` (e.g. `"EU"`), `getCode()` (`0` for US, `1` for EU, matching the React Native and Flutter SDKs), and the static `IterableDataRegion.from(String)` / `IterableDataRegion.from(int)` factories. `from(String)` accepts a region code in any case and also accepts a full API endpoint URL, so the iOS SDK's string-based data region values resolve without translation. **No action required** — the existing `setDataRegion(IterableDataRegion.EU)` API is unchanged.
- Added `IterableConfig.Builder.setInAppColorScheme()` and `setInAppColorSchemeProvider()` to control the color scheme reported to HTML in-app messages. The provider is evaluated for each new in-app message, allowing apps that keep their theme in Jetpack Compose state to return the current `LIGHT` or `DARK` scheme.

### Fixed
- Fixed a regression introduced in 3.6.5 ([SDK-717](https://iterable.atlassian.net/browse/SDK-717)) where `IterableCustomActionHandler.handleIterableCustomAction` was repeatedly fired with a stale action on every app foreground and every `initialize()` call after the first push. The `IterableCustomActionHandler` interface documents its boolean return value as "Reserved for future use", causing most clients (and the React Native SDK wrapper) to return `false`. The SDK incorrectly treated `false` as "action not yet consumed" and kept replaying the pending action. The handler is now treated as consumed once invoked, regardless of return value. Retrying only happens when the handler is `null` (SDK not yet initialized), which is the original SDK-307 intent. Affected versions: **3.6.5–3.10.1**.
- HTML in-app messages now follow the host activity's Android light-dark configuration instead of always rendering as if the device were in dark mode. Previously the in-app container always reported `prefers-color-scheme: dark` to the message HTML, so a campaign with an `@media (prefers-color-scheme: dark)` block rendered its dark styles even in light mode. Those campaigns now render their light styles in light mode; campaigns that don't declare dark styles, and rendering in dark mode, are unaffected.
- Fixed the keychain treating a transient crypto timeout as a permanent decryption failure. A slow AndroidKeyStore operation that exceeded the 500 ms timeout would wipe the stored email, userId, and auth token and disable encryption, forcing the user to re-authenticate (and request a new auth token) on the next launch. Crypto timeouts are now handled as transient without wiping credentials or disabling encryption for the device: a read that times out returns no value for that call (the stored ciphertext is left intact for the next attempt), and a write that times out stores that one value unencrypted (as the non-encrypted fallback already did) rather than clearing everything. The timed-out crypto operation is also cancelled so it no longer blocks subsequent reads/writes.
- `setExpiringAuthTokenRefreshPeriod` now validates its input instead of silently producing a broken refresh schedule. Previously a negative value was converted to a negative millisecond period and then *subtracted* when computing the refresh time, scheduling the refresh after the token had already expired; a very large value overflowed to a negative period with the same effect; and `null` threw a `NullPointerException` on unboxing. Invalid values (`null`, `NaN`, negatives) are now logged and ignored, leaving the period at whatever it was before the call — the 60 second default unless an earlier call set something else. Values above ~10 years are clamped to that ceiling rather than ignored. Zero remains valid and means the token is refreshed only once it has expired.
- An unrecognised data region no longer resolves silently. `IterableDataRegion.from(...)` and `setDataRegion(...)` log an error naming the supported values before falling back to `US`, so a misconfigured region surfaces in the logs instead of quietly routing EU-destined data to the US data center. `setDataRegion(null)` now falls back to `US` with an error instead of leaving the region unset. Error level is deliberate: these run while the config is still being built, before `IterableApi.initialize()` applies your `setLogLevel(...)`, so anything lower would never reach logcat.
- Fixed a `NullPointerException` in `EmbeddedSessionManager.updateDisplayCountAndDuration()` that could crash apps calling embedded session methods off the main thread. `EmbeddedSessionManager` is now internally synchronized, which also fixes concurrent modification of its impression map and duplicate session tracking when `endSession()` raced with itself. Thanks to [@Shamyyoun](https://github.com/Shamyyoun) for the report and initial fix.
- Ending an embedded session that has no impressions now actually ends the session, matching iOS. Previously `endSession()` returned early and left the session marked active, so the next foreground logged "Embedded session started twice" and kept the stale start time — inflating the reported duration of the next session that did have impressions by the time the app spent in the background. Sessions without impressions still send no tracking request, and sessions with impressions are tracked exactly as before.

### Changed
- Clarified that `setExpiringAuthTokenRefreshPeriod` takes **seconds**, with a default of 60. The unit and default are unchanged and match every other Iterable SDK.

### Deprecated
- `IterableConfig.Builder.setExpiringAuthTokenRefreshPeriod(Long)` — use the `double` overload instead, which accepts fractional seconds. The `Long` overload delegates to it and remains fully supported.
- `IterableConstants.BASE_URL_API` and `IterableConstants.BASE_URL_LINKS` — both are hardcoded to the US data region and are unused by the SDK, which resolves its endpoint from the configured `IterableDataRegion`. Use `IterableDataRegion.getEndpoint()` instead. They still resolve to the same values, so no action is required in this release. **They will be removed in 3.12.0** — if you reference either constant, switch to `IterableDataRegion.getEndpoint()` before upgrading to that version.

### Removed
- Removed the `encryptionEnforced` field from `IterableConfig`. **No action required.** 3.5.5 announced this option as removed and deleted its public setter, but a merge reinstated the field — without the setter — in 3.6.0, where it has sat unsettable and unread ever since. There has been no way to set it and no effect on SDK behaviour since 3.5.5, so no app can be affected. Storage behaviour is unchanged: use `setKeychainEncryption(boolean)` to control whether stored user data is encrypted, and `setDecryptionFailureHandler(...)` to be notified when the SDK cannot decrypt it.

## [3.10.1]
### Fixed
- Fixed a race in JWT auth refresh scheduling that could leave overlapping timers active and repeatedly call `IterableAuthHandler.onAuthTokenRequested()`. Refresh scheduling now has a single task owner, rejects stale or duplicate tasks, and logs each schedule, skip, fire, cancellation, and error with its refresh reason.

## [3.10.0]
### Added
- `IterableUnknownUserHandler` now reports unknown user criteria fetch results via two optional methods: `onCriteriaReceived(JSONObject criteria)` on a successful fetch and `onCriteriaFetchFailed(String reason)` on failure. This lets apps act (e.g. track an event or update the user) as soon as criteria are available, without racing the asynchronous criteria fetch. Both have default no-op implementations, so existing handlers are unaffected. Callbacks are delivered on the main thread and may fire on every fetch (initialization, foregrounding, and when visitor usage tracking is enabled), so implementations should handle being called repeatedly.
- Notification small-icon resolution now falls back through standard conventions — the Firebase `com.google.firebase.messaging.default_notification_icon` meta-data, `@drawable/notification_icon` (Expo / React Native), and `@drawable/ic_notification` — before defaulting to the app launcher icon. This fixes white-square notification icons on Android 5.0+ for apps that configure their icon through these conventions but don't set `iterable_notification_icon`.
- Added a `DEFER` response to `IterableInAppHandler.InAppResponse`, returned from `onNewInApp(message)`. Unlike `SKIP` (which permanently drops the message), `DEFER` leaves the message pending so the SDK reconsiders it on a later display pass (next foreground, sync, or newly arrived message). Use it for temporary, per-message suppression — for example while a splash screen is showing. Existing handlers returning `SHOW`/`SKIP` are unaffected.
- Added `IterableInAppManager.resumeInAppDisplay()` so apps can prompt the SDK to re-evaluate pending in-app messages once they become ready to display (e.g. after a splash screen is dismissed), without waiting for the next foreground/sync trigger. This is independent of `setAutoDisplayPaused(boolean)`: if auto display is paused, `resumeInAppDisplay()` will not show anything (and logs a warning) until you also call `setAutoDisplayPaused(false)`.
- Added `IterableApi.getInAppManagerOrNull()` and `IterableApi.getEmbeddedManagerOrNull()`, which return `null` when the SDK has not been initialized instead of a no-op manager. Use these when you need to detect the uninitialized state explicitly.

### Changed
- `IterableApi.getInAppManager()` and `IterableApi.getEmbeddedManager()` no longer throw a `RuntimeException` when called before `IterableApi.initialize()`. They now log an error and return a no-op manager (empty lists, ignored commands). To detect the uninitialized state explicitly, use the new `getInAppManagerOrNull()` / `getEmbeddedManagerOrNull()`.

### Migration guide
**No action required.** Existing `IterableInAppHandler` implementations returning `SHOW`/`SKIP` are unaffected.

To suppress an in-app temporarily (e.g. during a splash screen), return the new `DEFER` instead of `SKIP` — the message stays pending and is re-offered on a later display pass:

```java
new IterableConfig.Builder().setInAppHandler(message ->
    appIsShowingSplashScreen()
        ? IterableInAppHandler.InAppResponse.DEFER
        : IterableInAppHandler.InAppResponse.SHOW
).build();
```

Once ready, call `IterableApi.getInstance().getInAppManager().resumeInAppDisplay()` to re-check pending messages immediately instead of waiting for the next foreground/sync. Note that `resumeInAppDisplay()` does not unpause auto display — if you previously called `setAutoDisplayPaused(true)`, call `setAutoDisplayPaused(false)` to resume.

> **Kotlin:** add a `DEFER` branch to any exhaustive `when` over `InAppResponse`.

## [3.9.0]
### Added
- Added support for in-app messages in fully Jetpack Compose apps using a Dialog-based renderer (`IterableInAppDialogNotification`), removing the requirement for a `FragmentActivity`.
- New `IterableInboxToolbarView` — an opt-in, reusable toolbar component for the inbox UI. Configurable via the new Kotlin sealed interface `InboxToolbarOption`:
    - `None` (default) — no toolbar; behavior is unchanged from prior SDK versions.
    - `Default` — title-only toolbar above the inbox list.
    - `WithBackButton` — title plus a back navigation icon. The default back action calls `OnBackPressedDispatcher`; override it by having the host Activity or parent Fragment implement `IterableInboxToolbarBackListener`.
    - `Custom(layoutRes)` — inflates the integrator's own toolbar layout. Views tagged with the reserved ids `@id/iterable_reserved_inbox_toolbar_action` and `@id/iterable_reserved_inbox_toolbar_title` are auto-wired to the SDK's back handler and title binding respectively. Both ids are optional.
    - Configure programmatically via `IterableInboxFragment.newInstance(...)` (new 2-arg and 6-arg overloads) or via `IterableInboxActivity` intent extras (`TOOLBAR_OPTION` / `TOOLBAR_TITLE`).
    - Requires the host activity to use a `Theme.AppCompat` descendant when the toolbar is enabled.
- Added `appAlreadyRunning` field to `trackPushOpen`. New `trackPushOpen(int, int, String, boolean, JSONObject)` overload sends the value through; existing overloads default to `false`.

### Fixed
- Fixed a `TransactionTooLargeException` crash when displaying in-app messages with oversized HTML payloads. The HTML is no longer serialized into the fragment's saved instance state; it is reloaded from storage on recreation. In-apps with missing HTML now dismiss gracefully without registering tracking events, and a warning is logged for HTML payloads exceeding the recommended size.

## [3.8.0]
### Added
- New `IterableInAppDisplayMode` enum to control how in-app messages interact with system bars. Configure via `IterableConfig.Builder.setInAppDisplayMode()`:
  - `FORCE_EDGE_TO_EDGE` (default) — draws in-app content behind system bars with transparent status and navigation bars. This preserves the previous SDK behavior.
  - `FOLLOW_APP_LAYOUT` — matches the host app's system bar configuration automatically.
  - `FORCE_FULLSCREEN` — hides the status bar entirely for all in-app messages.
  - `FORCE_RESPECT_BOUNDS` — ensures in-app content never overlaps system bars, keeping UI elements like the close button always accessible.
- Added `imageScaleType` to `IterableEmbeddedViewConfig` to allow configuring how the image is scaled within the 16:9 container for embedded message views.
- Added default values to all `IterableEmbeddedViewConfig` constructor parameters for easier configuration.

### Fixed
- Fixed `IterableEmbeddedView` card layout rendering issues: image now displays at a 16:9 aspect ratio instead of collapsing to zero height, card container no longer expands to fill the parent, missing end margin on the card is now applied, bottom spacing on buttons is no longer cut off, and the image properly clips to the card's rounded corners.
- Fixed `ConcurrentModificationException` crash during device token registration caused by concurrent access to `deviceAttributes`.
- Fixed possible `NoSuchMethodException` crash on Android 5-10 caused by using `Map.of()` which is unavailable on those versions

### Migration guide
**No action required for most apps.** The default `FORCE_EDGE_TO_EDGE` preserves the existing behavior where in-app content draws behind system bars.

The inflated root of `IterableInboxFragment` is now a `LinearLayout` instead of a `RelativeLayout`. Subclasses that override `onCreateView` and cast `super.onCreateView(...)`'s return value to `RelativeLayout` should change the cast to `ViewGroup` (or `LinearLayout`).

If the close button in your fullscreen in-app messages is obscured by the status bar, you can fix it by choosing one of these modes:

```java
// Automatically match the host app's system bar configuration
IterableConfig config = new IterableConfig.Builder()
    .setInAppDisplayMode(IterableInAppDisplayMode.FOLLOW_APP_LAYOUT)
    .build();
```

```java
// Ensure in-app content never goes behind system bars
IterableConfig config = new IterableConfig.Builder()
    .setInAppDisplayMode(IterableInAppDisplayMode.FORCE_RESPECT_BOUNDS)
    .build();
```

### Removed
- Removed insecure `AES/CBC/PKCS5Padding` encryption from `IterableDataEncryptor`. The SDK now exclusively uses `AES/GCM/NoPadding`. The legacy CBC algorithm was only used on Android versions below KitKat (API 19), which have been unsupported since `minSdkVersion` was raised to 21.

## [3.7.0]
- Replaced the deprecated `AsyncTask`-based push notification handling with `WorkManager` for improved reliability and compatibility with modern Android versions. No action is required.
- Fixed lost event tracking and missed API calls with an auto-retry feature for JWT token failures.
- Added `onEmbeddedMessagingSyncSucceeded()` and `onEmbeddedMessagingSyncFailed()` callbacks to `IterableEmbeddedUpdateHandler` for monitoring embedded message sync results.

## [3.6.6]
### Fixed
- Fixed push notifications killing the existing activity when opened
- Fixed in-app message crash caused by WebView creation issues
- Fixed `BROADCAST_CLOSE_SYSTEM_DIALOGS` permission error on Android 12+ by restricting usage to Android SDK 30 and below

## [3.6.5]
### Fixed
- Fixed IterableEmbeddedView not having an empty constructor and causing crashes
- Fixed custom actions not working in background when SDK is not initialized
- Fixed double callback problem for setEmail with auto push registration

## [3.6.4]
### Fixed
- Updated `customPayload` of In-App Messages to be `@Nullable`

### Added
- Made `isIterableDeepLink` method public

## [3.6.3]
### Fixed
- Improved in-app message sizing and positioning calculations for better stability and performance, especially during device orientation changes

## [3.6.2]
### Added
- Added background initialization support to prevent ANRs during app startup. Use `IterableApi.initializeInBackground()` instead of `initialize()` to run initialization on a background thread while automatically queuing API calls until ready. See README for implementation details.
- Added `IterableApi.onSDKInitialized()` callback method to subscribe to initialization completion from multiple places in your app.
- Added `setWebViewBaseUrl()` configuration option to `IterableConfig` to support CORS for self-hosted custom fonts and external resources in WebView-based messages (in-app, inbox, embedded messages).

## [3.6.1]
### Added
- Added edge-to-edge support for in-app messages to ensure proper display on devices with notches, cutouts, and system bars. Test your in-app messages on various devices to ensure optimal display.

### Note
> **⚠️ Important**: The system applies white insets by default, which may contrast with dark-themed apps. Marketers can control the visual appearance using the background overlay option in the Iterable UI to choose appropriate background colors that work well with their app's theme.

## [3.6.0]
#### Added
- Introduces support for Unknown user activation: a feature that allows marketers to convert valuable visitors into customers. With this feature, the SDK can:
    - Fetch unknown user profile creation criteria from your Iterable project, and then automatically create Iterable user profiles for unknown users who meet these criteria.
    - Save information about a visitor's previous interactions with your application to their unknown user profile, after it's created.
    - Display personalized messages for unknown users (in-app, push, and embedded messages).
    - Merge unknown user profiles into an existing, known user profiles (when needed).
- `IterableConfig` is updated with an `enableUnknownUserActivation` flag that needs to be set to true to allow use of the unknown user activation functionality
- Unknown user activation is currently in public beta. If you'd like to learn more about it or discuss using it, talk to your Iterable customer success manager (who can also provide detailed documentation).
- To learn more, read [Unknown User Activation: Developer Docs](https://support.iterable.com/hc/sections/40078809116180).

## [3.5.16]
### Added
- Added offline support for disable push API requests, allowing requests to be queued and processed when network connectivity is restored

### Fixed
- Fixed KeyStoreException crash on Nexus 5 devices by adding proper error handling for SecretKeyEntry operations
- Added graceful fallback to plaintext storage when encryption initialization fails

## [3.5.15]
### Fixed
- Fixed JWT token refresh issues when app is in background, ensuring reliable token refresh in all app states
- Fixed inbox metadata null check issues to prevent crashes in inbox display

### Changed
- Migrated embedded message OOTB views to use Material Design buttons for better UI consistency
- Updated sample app Gradle configuration to use newer versions for better compatibility

## [3.6.0-beta3]

### Added
- Added consent logging functionality for unknown user activation feature

### Changed
- Enhanced unknown user activation with improved criteria fetching and user ID generation logic

### Fixed
- Fixed unknown user activation to ensure criteria is fetched on foregrounding the app by default
- Fixed unknown user ID generation to only occur once when multiple track calls are made
- Fixed consent timestamp handling when consent is revoked

## [3.5.14]
### Fixed
- Fixed auth token refresh when app is in background, ensuring reliable token refresh in all app states.

## [3.5.13]
### Fixed
- SDK now retries `trackPushOpen` call when JWT is missing, expired or invalid, ensuring reliable push tracking after token acquisition.

## [3.5.12]

### Added
- `EmbeddedSessionManager` methods are now public (previously library-scoped)

### Fixed
- Added timeout for crypto operations to prevent ANRs.

### Disabling Keychain Encryption
The Iterable SDK provides an option to disable encryption for keychain storage. By default, encryption is enabled to securely store sensitive user data.
To disable keychain encryption, set the `keychainEncryption` parameter to `false` when initializing the SDK:

```java
IterableConfig config = new IterableConfig.Builder()
    .setKeychainEncryption(false)  // Disable encryption for keychain storage
    .build();

IterableApi.initialize(context, apiKey, config);
```

### Changed
- Thanks to @MGaetan89 for modernizing the test infrastructure by replacing deprecated Robolectric APIs with AndroidX Test alternatives and removing unnecessary dependencies.

## [3.5.11]

### Fixed
- Fixed issue where text container shrinks when buttons are not present for the embedded OOTB views.
- Fixed issue where crashes are occurring due to conflicts in deep link handling
- Fixed data storage failures by adding plain text fallback when encryption fails.

### Added
- Added support for providing a list of placement ids to sync only certain placement ids.
- support for pre-release automation

## [3.6.0-beta2]

### Fixed
- This release includes fixes for the Unknown user activation private beta:
  - Criteria is now fetched on foregrounding the app by default. This feature can be turned off setting enableForegroundCriteriaFetch flag to false.
  - Unknown user ids are only generated once when multiple track calls are made.
- Unknown user activation is currently in private beta. If you'd like to learn more about it or discuss using it, talk to your Iterable customer success manager (who can also provide detailed documentation).

## [3.5.10]

### Added
- Added `mobileFrameworkInfo` configuration option to `IterableConfig` to identify the mobile framework (Flutter, React Native, or Native) being used with the SDK.
- Support for push notifications with text input. Pending intent is now mutable when buttons are of text input type.

## [3.5.9]

### Fixed
- Fixed notification tracking bug that prevents SDK from receiving push notifications when system notification settings are turned off.

## [3.5.8]

### Fixed
- Fixed logic issue where notifications were being disabled even when auto push registration was turned off

## [3.5.7]

### Added
- Support for JSON-only in-app messages, JSON-only messages are now handled by the `onNewInApp` handler and consumed after retrieval
- Enhanced notification state tracking to align with system notification permissions changes

## [3.5.6]

#### Fixed
- Fixed Crash while initializing IterableSDK on some devices (Unsupported IV Length).

## [3.5.5]

#### Added
- - Added `IterableDecryptionFailureHandler` interface to handle decryption failures of PII information. 

#### Removed
- Removed `encryptionEnforced` parameter from `IterableConfig` as data is now always encoded for security

#### Changed
- Migrated from EncryptedSharedPreferences to regular SharedPreferences to prevent ANRs while EncryptedSharedPreferences was created on the main thread. We are now using our own encryption library to encrypt PII information before storing it in SharedPreferences.

## [3.5.4]
#### Fixed
- In-Apps are now robust with animation, resolving flickering and animation issues observed on Pixel 6 Pro with API 35.
- Fixed an issue where AuthManager was not reset correctly when logging out a user.
- Fixed `ConcurrentModificationException` leading to crashes during application launches.
- Addressed a text truncation issue in Embedded Message templates for applications targeting Android 14 and Android 15.
- Improved InboxActivity compatibility with edge-to-edge layouts, ensuring seamless handling of notches and display cutouts.

## [3.6.0-beta1]

#### Added
- This release includes initial support for Unknown user activation, a feature that allows marketers to convert valuable visitors into customers. With this feature, the SDK can:
  - Fetch unknown user profile creation criteria from your Iterable project, and then automatically create Iterable user profiles for unknown users who meet these criteria.
  - Save information about a visitor's previous interactions with your application to their unknown user profile, after it's created.
  - Display personalized messages for unknown users (in-app, push, and embedded messages).
  - Merge unknown user profiles into an existing, known user profiles (when needed).
- Unknown user activation is currently in private beta. If you'd like to learn more about it or discuss using it, talk to your Iterable customer success manager (who can also provide detailed documentation).

## [3.5.3]
#### Fixed
- Fixed an [issue](https://github.com/Iterable/react-native-sdk/issues/547) where the SDK would crash if the `IterableInAppMessage` object was null when consuming an in-app message.

#### Changed
- SDK now provides more insight into JWT refresh failures, so you can take appropriate action in your application code. With this update, when a JWT refresh fails (for any  of various reasons), the SDK calls `onAuthFailure` on the `IterableAuthHandler` instance you can provide to the SDK at initialization.
    For more information, see the [documentation](https://support.iterable.com/hc/articles/360035019712) for Iterable's Android SDK.
- The  IterableAuthHandler's `onTokenRegistrationFailed(Throwable object)` has been replaced with `onAuthFailure(Throwable object)` which will be called when JWT token refresh fails.

## [3.5.2]
#### Added
 - Introducing a new method `setAuthRetryPolicy` in `IterableConfig` to set the retry policy for JWT token refresh.
 - You can now use method - `pauseAuthRetries(boolean pauseRetry)` to pause or resume the JWT token refresh retries.
 - `trackPurchase` method now accepts `attributionInfo` parameter to track purchase with attribution information.

#### Fixed
- Embedded manager listeners are active only if feature is enabled

## [3.5.1]

#### Fixed
- Embedded manager syncs messages as soon as user logs in
- Fixed a bug to prevent app crashes due to malformed authTokens
- Fixes a bug where push notifications opens would lead to app crashes
- Fixes a bug where crashes would occur due to SDK not being initialized

#### Changed
- Updates Glide library in embedded message OOTB views to version [4.16.0](https://github.com/bumptech/glide/releases/tag/v4.16.0)

## [3.5.0]
#### Added
- introduces support for embedded messaging: an eligibility–based, personalized messages sent from Iterable to your mobile and web apps, which can display them inline, using native interface components.
- To display embedded messages, you can use customizable, out-of-the-box components provided by the SDK (cards, notifications, banners), or you can build fully custom components of your own design.
- To learn more, read [Embedded Messages with Iterable's iOS SDK](https://support.iterable.com/hc/articles/23061840746900).

#### Changed
- `IterableConfig` is updated with an `enableEmbeddedMessaging` flag that needs to be set to true to allow use of embedded messaging functionality

## [3.5.0-beta1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.5.0-beta1)

## [3.4.17](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.17)
#### Added
- when JWT is invalid, `IterableAuthManager` is updated to fetch and store a new JWT token locally 
- `IterableRequestTask` now has a retry mechanism that fetches a new JWT token and retries the request if JWT is invalid
- retries are capped at a max of 5

## [3.4.16](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.16)
#### Fixed
- SDK now handles `null` scenarios preventing crashes when `IterableEncryptedSharedPreference` creation fails.
- Updated crypto library to version [1.1.0-alpha06](https://developer.android.com/jetpack/androidx/releases/security#1.1.0-alpha06). [1.1.0-alpha05](https://developer.android.com/jetpack/androidx/releases/security#1.1.0-alpha05) solves a race condition during creation process.

## [3.4.15](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.15)
#### Added

This release allows you to use projects hosted on Iterable's EU data center. If your project is hosted on Iterable's [European data center (EUDC)](https://support.iterable.com/hc/articles/17572750887444), configure the SDK to use Iterable's EU-based API endpoints:

_Java_

```java
IterableConfig config = new IterableConfig.Builder()
  // ... other configuration options ...
  .setDataRegion(IterableDataRegion.EU)
  .build();
IterableApi.initialize(context, "<YOUR_API_KEY>", config);
```

_Kotlin_

```kotlin
val configBuilder = IterableConfig.Builder()
   // ... other configuration options ...
  .setDataRegion(IterableDataRegion.EU)
  .build();
IterableApi.initialize(context, "<YOUR_API_KEY>", config);
```

#### Fixed
- Addressed React Native SDK push notification deep linking issues where the app would restart instead of resuming the last activity upon being backgrounded.
- Resolves an additional push notification problem wherein the customActionHandler and urlHandler were not being invoked in specific scenarios, as documented in issue #470. (Credit to @tnortman-jabra for the report and the fix)

## [3.4.14](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.14)
#### Added
- `IterableInAppManager.setRead` now accepts `IterableHelper.FailureHandler failureHandler`

#### Fixed
- Fixes an issue where `IterableInAppManager.removeMessage` caused build failure in React Native SDK pointing to legacy method calls.
- Fixes an issue where custom action handlers were not invoked when tapping on push notification when the app is in background.

## [3.4.13](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.13)
#### Added
- `IterableInAppManager.setRead` now accepts `IterableHelper.SuccessHandler successHandler`.
- `IterableApi.inAppConsume` now accepts `IterableHelper.SuccessHandler successHandler` and `IterableHelper.FailureHandler failureHandler`.

## [3.4.12](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.12)
#### Added
- `setEmail` and `setUserId` now accepts `IterableHelper.SuccessHandler successHandler` and `IterableHelper.FailureHandler failureHandler`.

#### Changed
- OTT devices (FireTV) will now register as `OTT` device instead of `Android` under user's devices.

## [3.4.11](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.11)

#### Added

- Custom push notification sounds! To play a custom sound for a push notification, add a sound file to your app's `res/raw` folder and specify that same filename when setting up a template in Iterable.

  Some important notes about custom sounds and notification channels:

  - Android API level 26 introduced [notification channels](https://developer.android.com/develop/ui/views/notifications/channels). Every notification must be assigned to a channel.
  - Each custom sound you add to an Iterable template creates a new Android notification channel. The notification channel's name matches the filename of the sound (without its extension).
  - To ensure sensible notification channel names for end users, give friendly names to your sound files. For example, a custom sound file with name `Paid.mp3` creates a notification channel called `Paid`. The end user can see this notification channel name in their device's notification channel settings.
  - Be sure to place the corresponding sound file in your app's `res/raw` directory.

- To help you access a user's `email` address, `userId`, and `authToken`, the SDK now provides convenience methods: `getEmail()`, `getUserId()`, and `getAuthToken()`.

#### Changed

- Updated the [Security library](https://developer.android.com/topic/security/data) and improved `EncryptedSharedPreferences` handling.

  To work around a [known Android issue](https://issuetracker.google.com/issues/164901843) that can cause crashes when creating `EncryptedSharedPreferences`, we've upgraded `androidx.security.crypto` from version `1.0.0` to `1.1.0-alpha04`. When `EncryptedSharedPreferences` cannot be created, the SDK now uses `SharedPreferences` (unencrypted).

  If your app requires encryption, you can prevent this fallback to `SharedPreferences` by setting the `encryptionEnforced` configuration flag to `true`. However, if you enable this flag and `EncryptedSharedPreferences` cannot be created, an exception will be thrown.

- Improved JWT token management. This change addresses an issue where `null` values could prevent the refresh of a JWT token.

#### Fixed

- Fixed an issue which could prevent in-app messages from respecting the **Position** value selected when setting up the template (top / center / bottom / full).

- Fixed crashes that sometimes happened during in-app message animations.

## [3.4.10](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.10)
This release includes support for encrypting some data at rest, and an option to
store in-app messages in memory.

#### Encrypted data

In Android apps with `minSdkVersion` 23 or higher ([Android 6.0](https://developer.android.com/studio/releases/platforms#6.0))
Iterable's Android SDK now encrypts the following fields when storing them at
rest:

- `email` — The user's email address.
- `userId` — The user's ID.
- `authToken` — The JWT used to authenticate the user with Iterable's API.

(Note that Iterable's Android SDK does not store the last push payload at
rest—before or after this update.)

For more information about this encryption in Android, examine the source code 
for Iterable's Android SDK: [`IterableKeychain`](https://github.com/Iterable/iterable-android-sdk/blob/master/iterableapi/src/main/java/com/iterable/iterableapi/IterableKeychain.kt).

#### Storing in-app messages in memory

This release also allows you to have your Android apps (regardless of `minSdkVersion`) 
store in-app messages in memory, rather than in an unencrypted local file.
However, an unencrypted local file is still the default option.

To store in-app messages in memory, set the `setUseInMemoryStorageForInApps(true)`
SDK configuration option (defaults to `false`):

_Java_

```java
IterableConfig.Builder configBuilder = new IterableConfig.Builder()
   // ... other configuration options ...
  .setUseInMemoryStorageForInApps(true);
IterableApi.initialize(context, "<YOUR_API_KEY>", config);
```

_Kotlin_

```kotlin
val configBuilder = IterableConfig.Builder()
   // ... other configuration options ...
  .setUseInMemoryStorageForInApps(true);
IterableApi.initialize(context, "<YOUR_API_KEY>", configBuilder.build());
```

When users upgrade to a version of your Android app that uses this version of
the SDK (or higher), and you've set this configuration option to `true`, the 
local file used for in-app message storage (if it already exists) is deleted
However, no data is lost.

#### Android upgrade instructions

If your app targets API level 23 or higher, this is a standard SDK upgrade, with
no special instructions. 

If your app targets an API level less than 23, you'll need to make the following
changes to your project (which allow your app to build, even though it won't
encrypt data):

1. In `AndroidManifest.xml`, add `<uses-sdk tools:overrideLibrary="androidx.security" />`
2. In your app's `app/build.gradle`:
   - Add `multiDexEnabled true` to the `default` object, under `android`.
   - Add `implementation androidx.multidex:multidex:2.0.1` to the `dependencies`.

## [3.4.9](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.9)
#### Added
- Added new methods for `setEmail`, `setUserId` and `updateEmail` which accepts `authToken`, providing more ways to pass `authToken` to SDK
- Added two interface methods - `onTokenRegistrationSuccessful` and `onTokenRegistrationFailed`. Override these methods to see if authToken was successfully received by the SDK.  

#### Changed
- `setAuthToken` method is now public allowing additional way to provide `authToken` to SDK. 

## [3.4.8](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.8)
#### Removed
- Removed collection of advertising ID.

#### Fixed
- Fixed an issue where `disableDevice` would get called with no device token.

## [3.4.7](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.7)
#### Added
- This release makes offline events processing available to all Iterable customers who'd like to use it — just ask your customer success manager to enable it for your account. Offline events processing saves a local copy of events triggered in your app while the device is offline (up to 1000 events). When a connection is re-established and your app is in the foreground, the events will be sent to Iterable. For more information, read [Offline events processing](https://support.iterable.com/hc/articles/360035395671#offline-events-processing).

## [3.4.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.6)
#### Fixed
- Fixed an issue where configurations would not be loaded. `config` in `IterableApi` is now accessed through sharedInstance.

## [3.4.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.5)
#### Fixed
- Fixed in-apps disappearing due to the functionality of loading HTML changing in Android SDK version 29+.

## [3.4.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.4)
#### Fixed
- Fixed in-app layouts always showing up in the `top` format.

## [3.4.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.3)
#### Added
- Notification Badging/Dots can be explicitly enabled or disabled in AndroidManifest by setting `iterable_notification_badging` value to `true` or `false`. [Read More.](https://support.iterable.com/hc/en-us/articles/115000331943#notification-badging-dots)

#### Fixed
- Fixed device registration failure users in JWT enabled projects.
- Fixed an issue where app would hide from app switcher when external links are deep linked from push notification.

## [3.4.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.2)
#### Fixed
- Fixed a regression with pending intents losing immutability that was causing issues on Android 12. (Thanks to @scaires)

## [3.4.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.1)
#### Fixed

- Notification Trampoline restriction is now handled by the SDK allowing push notification to work seamlessly on Android 12+.

## [3.4.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.4.0)
#### Fixed

- Prevented in-app messages from executing JavaScript code included in their HTML
  templates.
- Prevented web views from accessing local files.

#### Changed

- Changed two static methods on the `IterableApi` class, `handleAppLink` and
  `getAndTrackDeepLink`, to instance methods. To call these methods, grab an
  instance of the `IterableApi` class by calling `IterableApi.getInstance()`.
  For example, `IterableApi.getInstance().handleAppLink(...)`.

  > &#x26A0; **WARNING**
  > This is a breaking change. You'll need to update your code.

#### Added

- Added the `allowedProtocols` field to the `IterableConfig` class.

  Use this array to declare the specific URL protocols that the SDK can expect to
  see on incoming links (and that it should therefore handle). Doing this will
  prevent the SDK from opening links that use unexpected URL protocols.

  For example, this code allows the SDK to handle `http` and `custom` links:

  _Java_

  ```java
  IterableConfig.Builder configBuilder = new IterableConfig.Builder()
    .setAllowedProtocols(new String[]{"http", "custom"});
  IterableApi.initialize(context, "<YOUR_API_KEY>", config);
  ```

  _Kotlin_

  ```kotlin
  val configBuilder = IterableConfig.Builder()
    .setAllowedProtocols(arrayOf("http","custom"))
  IterableApi.initialize(context, "<YOUR_API_KEY>", configBuilder.build());
  ```

  Iterable's Android SDK handles `https`, `action`, `itbl`, and `iterable` links,
  regardless of the contents of this array. However, you must explicitly declare any
  other types of URL protocols you'd like the SDK to handle (otherwise, the SDK
  won't open them in the web browser or as deep links).

## [3.3.9](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.9)

#### Changed
- Auth keys and API keys will no more be logged in Android Logcat for security reasons.

#### Fixed
- Crash on closing system dialog is now addressed for Android 12+.

## [3.3.8](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.8)
#### Fixed
- Fixed an issue where push notifications retained data from previously sent notifications.

## [3.3.7](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.7)
#### Fixed
- When syncing in-app queues, new messages that already have `read` set to `true` will not spawn an `InAppDelivery` event.

## [3.3.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.6)
#### Fixed
- Added `android:exported` attribute to activities as required in Android 12.
- Pending intents now specify its mutability as required in Android 12. (Thanks to @sidcpatel!)

## [3.3.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.5)
#### Added
- Push notifications will now have timestamps on devices with SDK 17 and above.

## [3.3.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.4)
#### Added
- `updateCart` has been added to the SDK
- `dataFields` have been added as a field to `CommerceItem`

## [3.3.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.3)
#### Fixed
- Devices with Android 11 should now be able to open browser when performing open url actions instead of landing on the app.

## [3.3.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.2)
#### Added
- Added a new static method - `setContext` to `IterableAPI`. Use this method in your ReactNative project to pass context to IterableSDK from Application - `onCreate` method.

## [3.3.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.1)
#### Added
- The following properties have been added to the `CommerceItem` class:

  - `sku` - The item's SKU
  - `description` - A description of the item
  - `url` - A URL associated with the item
  - `imageUrl` - A URL that points to an image of the item 
  - `categories` - Categories associated with the item 

  Set these values on `CommerceItem` objects passed to the `IterableApi.trackPurchase` method.

#### Changed

- To resolve a breaking change introduced in Firebase Cloud Messaging [version 22.0.0](https://firebase.google.com/support/release-notes/android#messaging_v22-0-0), [version 3.3.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.1) of Iterable's Android SDK bumps the minimum required version of its Firebase Android dependency to [20.3.0](https://firebase.google.com/support/release-notes/android#messaging_v20-3-0).

  If upgrading to version 3.3.1 causes your app to crash on launch, or your build to fail, add the following lines to your app's `build.gradle` file:

  ```groovy
  android {
      ...
      compileOptions {
          sourceCompatibility JavaVersion.VERSION_1_8
          targetCompatibility JavaVersion.VERSION_1_8
      }
      ...
  }
  ```
  
- Updated minimum version for `firebase-messaging` to 20.3.0 to use `FirebaseMessaging.getToken()` instead of deprecated `FirebaseInstanceId.getToken()`.
- Notifications will now show timestamp.

## [3.3.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.0)
#### Added
- **Offline events processing** - This feature saves a local copy of events triggered in your app while the device is offline (up to 1000 events). When a connection is re-established and your app is in the foreground, the events will be sent to Iterable.
This feature is off by default, and we're rolling it out on a customer-by-customer basis. After you start using this version of the SDK, we'll send you a message before we enable the feature on your account (unfortunately, we can't give you an exact timeline for when this will happen). If you have any questions, talk to your Iterable customer success manager.

#### Removed
- Removed `legacyGCMSenderId` from `IterableConfig`.
- Removed deprecated functions `spawnInAppNotification` and redirected `getInAppMessages` to be called from `IterableInAppManager`.

#### Changed
- Updated minimum version for `firebase-messaging` to 19.0.0.
- Added dependency on Kotlin standard library.

## [3.2.14](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.14)
#### Fixed
- Non-silent inbox messages will now properly account for the read state.

## [3.2.13](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.13)
#### Added
- In-app message prioritization - Ordering the display of in-app messages based on a priority you select in Iterable when creating in-app campaigns

## [3.3.0-beta3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.0-beta3)
#### Added
- Support for the display of a custom message (title and body) in an empty mobile inbox.
    For more details, see [Customizing Mobile Inbox on Android](https://iterable.zendesk.com/hc/articles/360039189931#empty-state)
- Support for syncing in-app message read state across multiple devices:
  - When the SDK fetches in-app messages from Iterable, it examines each message's `read` field to determine if it has already been read.
  - The SDK's default implementation no longer automatically displays in-app messages that have already been seen on another device (even if those messages were _not_ configured to go directly to the inbox).

  If you'd like to try out these beta features, talk with your Iterable customer success manager.

## [3.2.12](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.12)
#### Added
- Support for the display of a custom message (title and body) in an empty mobile inbox.
    For more details, see [Customizing Mobile Inbox on Android](https://iterable.zendesk.com/hc/articles/360039189931#empty-state)
- Support for syncing in-app message read state across multiple devices:
  - When the SDK fetches in-app messages from Iterable, it examines each message's `read` field to determine if it has already been read.
  - The SDK's default implementation no longer automatically displays in-app messages that have already been seen on another device (even if those messages were _not_ configured to go directly to the inbox).

## [3.2.11](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.11)
#### Changed
- Changed the timeout for GET calls (`/inApp/getMessages` in particular) from 3 to 10 seconds.

#### Fixed
- Fixed a crash that would sometimes happen when dismissing an in-app message while the app is in background.

## [3.3.0-beta1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.3.0-beta1)
#### Added
- This beta SDK release includes support for two new Iterable features (both of which are in beta):

	- Offline events processing - Capturing engagement events when a device is offline and sending them to Iterable when a network connection is reestablished
	- In-app message prioritization - Ordering the display of in-app messages based on a priority you select in Iterable when creating in-app campaigns

  If you'd like to try out these beta features, talk with your Iterable customer success manager.

## [3.2.10](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.10)
#### Fixed
- Fixed Firebase check to work without a Firebase database URL in `google-services.json` that may not be present in some recently created Firebase projects.

## [3.2.9](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.9)
#### Added
- Added support for delayed initialization of the SDK. While we still recommend calling `IterableApi.initialize` in `Application#onCreate`, apps initializing the Iterable SDK later should now work properly with push actions and background push notifications without issues.

#### Fixed
- Fixed `IllegalStateException` crash in `IterableInAppFragmentHTMLNotification` by adding safety checks before dismissing the in-app dialog.
- Fixed a crash in the in-app dialog that could occur in some cases when the device is rotated while the in-app dialog is beginning to load.
- Fixed a crash in `IterablePushActionReceiver` when `extras` are `null`. This was only happening in automated analysis tools and not in production, but was nevertheless showing up in crash reports.

## [3.2.8](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.8)
#### Added
- Added support for in-app animations. Select the checkbox to use preset animations when creating a template to see this feature in action.
- Added support to set custom color and transparency for in-app background.

#### Fixed
- Fixed an issue where closing an in-app could crash the app if the message gets deleted from another logged in device while it is being displayed.

#### Changed
- The method `getExpiresAt` in `IterableInAppMessage` is now public.

## [3.2.7](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.7)
#### Added
- Added authentication support.

## [3.2.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.6)
#### Added
- Added a new method - `setAutoDisplayPaused` to `InAppManager`. This method pauses the display of in-app messages and can be used to prevent interruptions in certain areas of your app.

#### Changed
- Changed `messageId` argument to be non-null in `trackPushOpen`.

#### Fixed
- Fixed an issue where the in-app message queue wasn't being refreshed on app launch.
- Removed warning messages from logs when using string resources for notification channel name.

## [3.2.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.5)
#### Changed
- `app_name` was removed from published strings and replaced with plain string values in test manifests.
- `disableToken` now disables all devices with the current device token when `email` and `userId` are not set.

#### Fixed
- Fixed an issue where in-app click events were not being registered after displaying an in-app message.
- Fixed NullPointerExceptions in `IterableInAppFragmentHTMLNotification` that could occur in some cases when the activity is destroyed and recreated.
- Fixed an issue where in-app messages were not getting cleared upon logout.

## [3.2.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.4)
#### Added
- Added support for new parameters - `mergeNestedObject` in `updateUser` method.
- Added public methods - `setDeviceAttribute` and `removeDeviceAttribute` to support additional device attributes.

#### Fixed
- Method tracing now logs only in VERBOSE log level.

## [3.2.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.3)
#### Added
- `IterableInAppMessage` now stores the `campaignId` it belongs to. (Thanks to @nkotula!)

#### Changed
- The SDK now uses `DialogFragment` to show in-app messages. In-app messages are more stable than before and resilient to device configuration changes like device rotation.

## [3.2.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.2)
#### Fixed
-  Fixed an ArrayIndexOutOfBoundsException in IterableRequest which is thrown from inside HttpUrlConnection/OkHttp module in certain Android firmwares

## [3.2.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.1)
#### Added
- Added support for new parameters - `subscribedMessageTypeIDs`, `campaignId`, `templateId` in `updateSubscriptions` method.

## [3.2.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.2.0)
#### Added
- **[Mobile Inbox](https://github.com/Iterable/iterable-android-sdk/blob/master/README.md#mobile-inbox)**

    Changes since beta:
     - Added support for various ways to customize the default interface for a mobile inbox
     - Added a sample project that demonstrates how to customize the default interface for a mobile inbox
     - Added tracking for inbox sessions (when the inbox is visible in the app) and inbox message impressions (when a individual message's item is visible in the mobile inbox message list)

#### Removed
- Removed all old initialization methods starting with `sharedInstanceWithApiKey`
- Removed `sendPush` methods (these API methods can't be called from mobile apps)
- Removed all deprecated methods with extra parameters for push registration:
  - `void registerDeviceToken(String token)` is the only one available now for token registration
  - `void disablePush()` is the only one available for disabling the current push token
  - Platform is always FCM, and push integration name is taken from `IterableConfig`

#### Changed
- The SDK now depends on *AndroidX* libraries. [Migrate your app to use AndroidX](https://developer.android.com/jetpack/androidx/migrate) before using version 3.2.0 or higher of the SDK.
- When `pushIntegrationName` is not set on `IterableConfig`, the SDK now defaults it to the app's package name.
If you've set up your push integration with the new Mobile Apps UI, you don't have to specify `pushIntegrationName` in the SDK anymore.

## [3.1.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.6)
#### Added
- Added a new static method to `IterableFirebaseMessagingService`: `isGhostPush`. Use this method to determine whether a Firebase message is an Iterable ghost push or silent push message.

#### Fixed
- Fixed the height of full-screen in-app messages to make sure they're not clipped by the Android navigation bar.
- The SDK doesn't log an error message anymore when a custom notification channel name is not set.

## [3.1.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.5)
#### Changed
- Automatic push registration is now only done if the app is running in foreground

## [3.1.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.4)
#### Added
- Push notifications now also display image thumbnails when collapsed

#### Changed
- Connection timeout for GET requests is now 3 seconds, to match other request timeouts
- `Api-Key` header is now also used for GET requests

#### Fixed
- Fixed possible exceptions when an in-app message is not on the screen when it's being resized

## [3.1.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.3)
#### Fixed
- Fixed a NullPointerException that could occur in some cases when trying to get Advertising ID

## [3.1.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.2)
#### Changed
- Removed FirebaseInstanceIDService dependency to support newer versions of `firebase-messaging` library. This bumps the minimum required version of `firebase-messaging` to 17.4.0.

#### Fixed
- Fixed deserialization of in-app messages stored with beta versions of the SDK

## [3.1.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.1)
#### Added
- SDK platform and version is now sent with every API request via headers

#### Changed
- `Api-Key` header name is now used for the API key instead of `api_key`, for consistency with HTTP header naming conventions

#### Fixed
- Fixed an issue that could cause the SDK not to persist in-app message properties (processed/consumed)
- Fixed a NullPointerException that could occur in IterableActivityMonitor if it was initialized after application start

## [3.1.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.1.0)

#### Added
**BREAKING CHANGES**

The in-app messaging implementation has been significantly improved:

* The SDK now maintains a local queue and keep it in sync with the server-side queue automatically
* Iterable servers now notify apps via silent push messages whenever the in-app message queue is updated
* In-app messages are shown by default whenever they arrive

Check the [In-app messages documentation](https://github.com/Iterable/iterable-android-sdk#in-app-messages) for more details.

Please refer to the [Migration guide](https://github.com/Iterable/iterable-android-sdk#migrating-in-app-messages-from-the-previous-version-of-the-sdk) if you've been using in-app messages in your app and updating a newer version of the SDK.

#### Changed
- **BREAKING CHANGE:** Added `IterableContext` argument to `IterableCustomActionHandler`
  
  The new method signature is:
  ```java
  boolean handleIterableCustomAction(IterableAction action, IterableActionContext actionContext)
  ```
  `actionContext` can be used to determine where the call is calling from - push message, in-app message, or a deep link.
- The SDK now sets `notificationsEnabled` flag on the device to indicate whether notifications are enabled for the app
- Changes to in-app links:
  - `action://` URL scheme is now reserved for app-specific custom actions.
  When a user clicks on a link with `href` = `action://myCustomAction`, the SDK calls `IterableCustomActionHandler.handleIterableCustomAction` with action type set to `myCustomAction`.
  - `iterable://` URL scheme is now reserved for actions handled by the SDK (i.e. future versions of the SDK may define `iterable://delete` as an action to delete the in-app message)
  - `itbl://` links will keep working as custom actions (similar to `action://` URLs) for backwards compatibility, but `itbl://` namespace is deprecated in favor of `action://`.
  - **Migration:** if you've been using `itbl://` links in the past, please update your templates with `action://` instead
- Connect timeout for deeplink resolution is now 3 seconds

#### Removed
- `spawnInAppNotification` has been removed. Please refer to the in-app migration guide (above)

#### Fixed
- Fixed the URL parameter in `inAppClick` event

## [3.0.9](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.9)
#### Changed
- The SDK now passes `preferUserId` flag to create a user by userId if it does not exist when using userId to identify the user
- Incresed the deep link timeout to 3 seconds

#### Fixed
- Fixed InAppClick event parameter to properly track the URL that was clicked
- Fixed a NullPointerException when an in-app message was being shown while the app was in background

## [3.0.8](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.8)
#### Added
- Added an option to specify notification channel name via manifest metadata (`iterable_notification_channel_name`)
- Added support for color resource references in `iterable_notification_color` manifest metadata parameter

#### Changed
- `updateEmail` can now be used if the user is identified with userId
- Connection timeout is now 3 seconds

#### Fixed
- Fixed a NullPointerException when the app has a plain-text label in `AndroidManifest.xml` instead of a string resource reference

## [3.0.7](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.7)
#### Added
- Added `updateEmail` method with success & failure callbacks

## [3.0.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.6)
#### Added
- Added public methods to `IterableFirebaseMessagingService` and `IterableFirebaseInstanceIDService` that can be called from a custom `FirebaseMessagingService` subclass

## [3.0.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.5)
#### Added
- Added a new field to `IterableConfig` - `logLevel` - to specify the log level for Iterable SDK log messages

#### Changed
- The SDK now uses `preferUserId` flag to create a user by userId instead of the deprecated `createUserForUserId` API

#### Fixed
- The SDK now catches any RuntimeExceptions that may sometimes happen when calling `getAdvertisingIdInfo`
- `registerDeviceToken` and `disableToken` now use the email/userId that was set at the time of the call, to handle login/logout correctly

## [3.0.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.4)
#### Added
- Added support for user registration with userId. The SDK will now create a new user for userId if it does not exist before registering the device on the user's profile.

## [3.0.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.3)
#### Added
- Added new device fields (Iterable SDK version, app version, app package name) to `registerDeviceToken` call
- Deferred Deep Linking support

#### Fixed
- Fixed a NullPointerException when an in-app was resized after being dismissed

## [3.0.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.2)
#### Added
- The SDK now registers the token when a new email/userId is set and disables the old device if email/userId was previously set and then changed. This can be disabled by setting `autoPushRegistration` to `false` in `IterableConfig`.

#### Fixed
- Fixed a NullPointerException when SDK isn't initialized in Application#onCreate and the app is opened from a push notification

## [3.0.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.1)
 _Released on 2018-08-10_

#### Fixed
- The new email is now persisted when `updateEmail` is called
- SDK now ensures that only one in-app message can be shown at a time

## [3.0.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/3.0.0)
 _Released on 2018-07-30_
#### Added
- Full FCM support
- Added support for push action buttons
- Added a new SDK initialization method that takes `IterableConfig` object with configuration options
- User ID/email is now decoupled from SDK initialization. It can be changed by calling `setEmail` or `setUserId` on the `IterableApi` instance.
- The SDK now stores attribution data within 24 hours of opening the app from a push notififcation or from an App Link in an email
- Added two handlers: `IterableUrlHandler` and `IterableCustomActionHandler` that can be used to customize URL and custom action handling for push notifications
- Added `getPayloadData()` method to retrieve the entire notification payload for the notification that opened the app (thanks @steelbrain)

#### Removed
- Removed GCM support

#### Changed
- Old initialization methods (`sharedInstanceWithApiKey`) are now deprecated
- Old `registerForPush` and `registerDeviceToken` methods are now deprecated

#### Migration Notes
1. If you're using GCM, update your Android app to Firebase Cloud Messaging
2. Replace `IterableAPI.sharedInstanceWithApiKey(...)` with the following:
```java
IterableConfig config = new IterableConfig.Builder()
        .setPushIntegrationName("myPushIntegration")
        .setUrlHandler(this)        // If you want to handle URLs coming from push notifications
        .build();
IterableApi.initialize(context, "YOUR API KEY", config);
```
3. Call `registerForPush()` to retrieve the push token and register the device.
4. User email/userId is now persisted, so you'll only need to call `setEmail` or `setUserId` when the user logs in or logs out.
5. The SDK now tracks push opens automatically, as long as the SDK is initialized in `Application`'s `onCreate`. See README for instructions. Once it is set up, remove all direct calls to `trackPushOpen`.

## [2.2.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.5)
 _Released on 2018-03-31_
 
#### Changed
- Updated requests to not send when there is an exception while constructing the JSON request body.
 
#### Fixed
- Fixed the reference to internal fields in NotificationCompat.Builder for buildVersion 27.

## [2.2.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.4)
 _Released on 2018-03-07_
 
#### Fixed
- Fixed the load sequence for retrieving a notification image.

## [2.2.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.3)
 _Released on 2018-01-22_
 
#### Added
- Added non-empty data body for notification rendering.
- Added default channel id support.

## [2.2.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.2)
 _Released on 2017-11-30_
 
#### Fixed
- Fixed error in IterablePushRegistration when `getDeviceToken` returns an empty PushRegistrationObject.

## [2.2.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.1)
 _Released on 2017-11-20_
 
#### Added
- Added the `updateSubscriptions` function to create to modify channel, list, and message subscription preferences.

## [2.2.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.2.0)
 _Released on 2017-11-03_
 
#### Added
- Added support for html based in-app notifications.

## [2.1.9](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.9)
 _Released on 2017-10-20_
 
 
#### Fixed
- Fixed payload path for image url.

## [2.1.8](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.8)
 _Released on 2017-07-28_
 
#### Added
- Added support for android image notifications.
 
#### Fixed
- Fixed load error for empty image url.

## [2.1.7](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.7)
 _Released on 2017-07-19_
 
#### Fixed
- Fixed in-app button clicks without an action defined.

## [2.1.6](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.6)
 _Released on 2017-07-19_
 
#### Added
- Added the in-app consume logic to automatically remove the notification from list of in-app notifications.

#### Fixed
- Fixed the payloadfor trackInAppClick to contain the userId.

## [2.1.5](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.5)
 _Released on 2017-06-09_
 
#### Added
- Added full support for newly created Firebase applications
- Added new functionality for `registerForPush` which takes in the optional pushServicePlatform
	- `IterableConstants.MESSAGING_PLATFORM_GOOGLE` (GCM)
	- `IterableConstants. MESSAGING_PLATFORM_FIREBASE` (FCM)
- `IterableFirebaseInstanceIDService` handles firebase token registrations automatically on install.
- Added in default tracked device values for `registerDeviceToken`

#### Changed
- Changed IterablePushRegistrationGCM to IterablePushRegistration so the registration class is not GCM specific.
- Changed the disable logic to no longer enable the deviceToken prior to disabling.

## [2.1.4](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.4)
 _Released on 2017-02-23_

#### Fixed
- fixed uploaded pom file

## [2.1.3](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.3)
 _Released on 2017-02-22_

#### Added
- Added support for Android deeplink tracking
- `getAndTrackDeeplink` tracks a click and returns the destination url.

## [2.1.2](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.2)
 _Released on 2017-01-09_

#### Changed
- Updated the PendingIntent request code to use the messageId instead of the current timestamp.

## [2.1.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.1)
 _Released on 2017-01-09_

#### Fixed
- fixed overwritten pushnotification metadata on subsequent notifications

## [2.1.0](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.1.0)
 _Released on 2016-12-28_

- added support for In-App Notifications with different views layouts
	- Full screen 
	- Bottom
	- Center
	- Top
- includes tracking for In-App opens and clicks
- includes support for GET requests

## [2.0.1](https://github.com/Iterable/iterable-android-sdk/releases/tag/2.0.1)
 _Released on 2016-10-13_
 
#### Added 
- Added ability to send data by userId

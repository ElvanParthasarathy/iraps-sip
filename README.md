# iraparthasarathy-sip (`iraps-sip`) — Pure-Kotlin Android SIP & RTP Engine

Pure-Kotlin, zero-NDK Android VoIP library (`.aar`) built for **BSNL FTTH SIP calling**, custom Android SIP dialer clients, and private voice VLAN networks.

Used in **[BSNL Voice](https://github.com/ElvanParthasarathy/bsnl-voice)** ([App page & screenshots](https://elvanparthasarathy.vercel.app/products/bsnl-voice)).

> **Security:** No credentials or passwords are hardcoded in this library. Pass credentials at runtime from your host dialer Settings screen or store them app-locally with `IraSipSettingsStore` (`MODE_PRIVATE`).

## Built-In Proven Fixes
- Auto `Via:` / `Contact:` / SDP `c=IN IP4` rewrite from server `Via: received=` (fixes `RX=0` on BSNL).
- BSNL-compatible Digest Auth (omits `algorithm=` when server omits it, caps retry loop, checks `CSeq`).
- Fresh ephemeral SIP port + `REGISTER` on Wi-Fi reconnect / IP change (`NetworkCallback`, `NO WIFI` guard).
- Pre-call freshness check (waits for in-flight `REGISTER` before dialing).
- Rolling RTP port pool (`16000..16996`) + fresh random `SSRC`, `seq`, and `timestamp` per call.
- Exact `RTCP-RR` SSRC block verification + fast auto `re-INVITE` self-healing on `RC=0` / high TX loss.
- Exact `CANCEL` `branch=` matching + stray late `200 OK` cleanup (`ACK` + `BYE`).
- Direct `AudioTrack.write()` (`4x` buffer) + external-only `AudioDeviceCallback` guard + AEC/NS.
- `IraCallForegroundService` (`foregroundServiceType="microphone"`) auto-merged via manifest so screen-off never silences mic capture.
- `IraBsnlDialPlan.normalize()` for Indian mobile (`0$1`), short codes (`100/108/112/198/1503`), toll-free (`1800/1860`), and STD (`0*`).

## Drop Into Any Android Dialer

### Option A: Prebuilt AAR (`dist/iraparthasarathy-sip-1.0.0.aar`)
1. Copy `dist/iraparthasarathy-sip-1.0.0.aar` into your dialer's `app/libs/`.
2. Add to `app/build.gradle.kts`:
```kotlin
dependencies {
    implementation(files("libs/iraparthasarathy-sip-1.0.0.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
}
```

### Option B: Include as Gradle Module
In `settings.gradle.kts`:
```kotlin
include(":iraparthasarathy-sip")
project(":iraparthasarathy-sip").projectDir =
    file("../iraparthasarathy-sip/iraparthasarathy-sip")
```
In `app/build.gradle.kts`:
```kotlin
implementation(project(":iraparthasarathy-sip"))
```

## Minimal Plug-In Code
```kotlin
val store = IraSipSettingsStore(context)
val engine = IraSipEngine(context)

engine.addListener(object : IraSipListener {
    override fun onStateChanged(snapshot: IraSipSnapshot) {
        // Bind snapshot.regState, snapshot.callState, snapshot.media to your dialer UI
    }
    override fun onIncomingCall(callerNumber: String) {
        // Show incoming call UI -> engine.answer() / engine.reject()
    }
    override fun onCallEnded(reason: String) {
        // Return dialer to idle
    }
})

// Save from your Settings screen (never hardcode passwords):
val cfg = IraBsnlPreset.create(
    username = userFromSettings,
    password = passwordFromSettings,
    server = serverFromSettings,
    port = 5060,
    hostActivityClassName = "com.yourdialer.MainActivity"
)
store.save(cfg)

engine.start(store.load())
engine.register("startup")

// Dial (auto-normalizes Indian mobile numbers to leading 0):
engine.call(numberFromDialer)
engine.setSpeaker(true)
engine.setMuted(false)
engine.hangup()
```

## Required Runtime Permissions (Host Dialer)
- `android.permission.RECORD_AUDIO`
- `android.permission.POST_NOTIFICATIONS` (Android 13+)

*(All manifest permissions and `IraCallForegroundService` merge automatically from the AAR.)*

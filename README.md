# blood-android-os

Reusable, strongly typed Android OS glue for [Blood](https://github.com/anomalyco/blood) 0.0.26 Android apps.

Instead of hand-rolling per-app Kotlin/JNI wrappers, JSON serializers, and R8 keep rules, add `blood-android-os` once to get capability-scoped Blood services, offline in-memory `provide { ... }` test layers, a C23 JNI bridge, pure-Java Android host shims (zero Kotlin stdlib or Jetpack Compose dependencies), and ready-to-use R8 full-mode keep rules.

## Modules

| Module | Blood Service | Offline Test Layer | Android Host Shim |
| --- | --- | --- | --- |
| `keystore.blood` | `android_os.Keystore` | `Keystore.Memory` + `KeystoreControl` | `AndroidKeystore.java` (Android Keystore AES-256-GCM + alias-bound AAD) |
| `clipboard.blood` | `android_os.Clipboard` | `Clipboard.Memory` + `ClipboardControl` | `AndroidClipboard.java` (Android 13+ `EXTRA_IS_SENSITIVE` for OTPs/secrets) |
| `notifications.blood` | `android_os.Notifications` | `Notifications.Memory` + `NotificationsControl` | `AndroidNotifications.java` (channels, actions, cancel, deep-link tap events) |
| `system.blood` | `android_os.System` | `System.Memory` + `SystemControl` | `AndroidSystem.java` (haptics, share sheet, URL launch, photo picker, permissions) |
| `contacts.blood` | `android_os.Contacts` | `Contacts.Memory` + `ContactsControl` | `AndroidContacts.java` (`ContactsContract` + `CallLog` queries) |
| `telecom.blood` | `android_os.Telecom` | `Telecom.Memory` + `TelecomControl` | `BloodInCallService.java` (optional `InCallService` + default-dialer bridge) |
| `bridge.blood` | `android_os.Bridge` | Mock `Bridge` or `Bridge.Native` | `AndroidOsHost.java` + `WireCodec.java` + `native/android_os_jni.c` |

## Installation

Add the package to your Blood app:

```sh
blood pkg add github:willsmanley/blood-android-os@v0.1.0 --allow-ffi
blood pkg lock
```

Or declare it in `package.blood`:

```blood
Package {
    name: "com_example_app"
    entry: "com_example_app.main"
    deps: [
        Dep {
            name: "android_os"
            source: .Git {
                url: "https://github.com/willsmanley/blood-android-os.git"
                tag: "v0.1.0"
            }
            allow_ffi: true
        }
    ]
}
```

## Blood Usage

### Registering JNI in `JNI_OnLoad`

Call `android_os.register_jni(vm)` inside your app's `JNI_OnLoad` (alongside `ui.android` registration if you also embed `BloodView`):

```blood
@export("JNI_OnLoad")
pub fn jni_on_load(vm: u64, _reserved: u64) -> i32 needs { android_os.BridgeNative } {
    android_os.register_jni(vm)
}
```

### Production Wiring (`provide { android_os.Live }`)

```blood
pub fn save_session_token(token: str) needs { android_os.Keystore, android_os.Clipboard } fails { android_os.Error } {
    android_os.Keystore.put_str("session_token", token)?
    android_os.Clipboard.set_sensitive("482910", "Verification code")?
}

pub fn run_on_android() fails { android_os.Error } {
    provide { android_os.BridgeNative, android_os.Live } {
        save_session_token("example-bearer-token")?
        while android_os.poll_event()? is .Some(ev) {
            match ev {
                .NotificationTap { tap } => { /* route tap.deep_link */ },
                .PhotoPicked { photo } => { /* inspect photo */ },
                .PermissionResult { batch } => { /* inspect batch.results */ },
                .CallStateChanged { call } => { /* update in-call UI */ },
                .CallAudioChanged { audio } => { /* update audio button */ },
                .CallRemoved { call_id } => { /* remove call row */ },
            }
        }
    }
}
```

### Offline Unit Testing (`provide { android_os.Memory }`)

Every service ships a pure in-memory layer and a paired `*Control` service for deterministic tests with zero JVM or FFI:

```blood
test "copies OTP with sensitive flag and stores token" {
    provide { android_os.Memory } {
        save_session_token("test-token")?
        assert android_os.Keystore.get_str("session_token")? == .Some("test-token")
        let clip = android_os.ClipboardControl.last_entry()
        assert clip is .Some(e) && e.sensitive && e.text == "482910"
    }
}
```

## Android / Gradle Integration

All Android host shims in `java/` are pure Java targeting Android API 28+ (`compileSdk 35+`) with zero Kotlin or Jetpack dependencies. Point your Android module at the vendored or checked-out `blood-android-os` directory:

```kotlin
// app/build.gradle.kts
android {
    compileSdk = 35
    defaultConfig {
        minSdk = 28
    }
    sourceSets["main"].java.srcDir("../third_party/blood-android-os/java")
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "../third_party/blood-android-os/consumer-rules.pro",
            )
        }
    }
}
```

Attach the host in your `Activity`:

```java
package com.example.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import dev.willsmanley.blood.androidos.AndroidOsHost;

public final class MainActivity extends Activity {
    static {
        System.loadLibrary("example_app");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AndroidOsHost.attach(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        AndroidOsHost.onNewIntent(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        AndroidOsHost.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        AndroidOsHost.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    @Override
    protected void onDestroy() {
        AndroidOsHost.detach(this);
        super.onDestroy();
    }
}
```

### Optional `BloodInCallService` Manifest Registration

Only add this service entry if your app acts as a dialer / in-call UI:

```xml
<service
    android:name="dev.willsmanley.blood.androidos.BloodInCallService"
    android:exported="true"
    android:permission="android.permission.BIND_INCALL_SERVICE">
    <meta-data
        android:name="android.telecom.IN_CALL_SERVICE_UI"
        android:value="true" />
    <intent-filter>
        <action android:name="android.telecom.InCallService" />
    </intent-filter>
</service>
```

### Android Auto Backup Exclusion for `AndroidKeystore`

`AndroidKeystore` stores AES-256-GCM ciphertexts in `blood_android_os_keystore_v1.xml` encrypted under a non-exportable `AndroidKeyStore` key. Exclude that shared preferences file from Android Auto Backup (`res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`) so restored devices never load undecryptable ciphertexts:

```xml
<!-- res/xml/backup_rules.xml (API <= 30) -->
<full-backup-content>
    <exclude domain="sharedpref" path="blood_android_os_keystore_v1.xml" />
</full-backup-content>

<!-- res/xml/data_extraction_rules.xml (API 31+) -->
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="blood_android_os_keystore_v1.xml" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="blood_android_os_keystore_v1.xml" />
    </device-transfer>
</data-extraction-rules>
```

## Development & Verification

```sh
# Typecheck, lint, and run all Blood + C23 JNI bridge tests
blood check --all-errors
blood lint
blood test

# Cross-compile the Android ARM64 cdylib (requires ANDROID_NDK_HOME)
blood build android_os --target android-arm64 --emit cdylib -o build/libandroid_os.so

# Compile all Java shims against the Android SDK
javac -cp "$ANDROID_HOME/platforms/android-35/android.jar" -d build/classes \
    java/dev/willsmanley/blood/androidos/*.java
```

## License

MIT — see [LICENSE](LICENSE).

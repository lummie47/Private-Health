# Private Health

[Русский](README.md) · **English**

Private Health pairs a Wear OS watch with an Android phone over Bluetooth. The watch records heart rate and steps. On the phone, you can review your history, explore charts, and edit your sleep timeline. Neither app requests the `INTERNET` permission.

## Screenshots

**On the watch**, tap to record when you go to bed, read, wake up, or get up. Each tap saves a timestamp. Tapping “Going to bed” alone does not count as time asleep.

<p align="center">
  <img src="docs/images/watch-marks.png" width="720" alt="Watch home screen with heart rate and steps, followed by quick actions for recording sleep-related events">
</p>

**On the phone**, select an interval on the sleep timeline and mark it as reading or time awake. You can undo the edit at any time. The original measurements stay intact, and gaps in the data remain visible.

<p align="center">
  <img src="docs/images/sleep-editor.png" width="440" alt="Sleep timeline and heart rate chart in dark mode alongside the interval editor in light mode">
</p>

*Both screenshots use sample data.*

## Getting started

The app interface is in Russian. The labels below match what you will see on each device.

1. On the watch, open **Сбор данных** (Data collection). Grant access to the measurements you want, choose a collection mode, and turn it on.
2. On the phone, open **Данные → Безопасность** (Data → Security). On the watch, open **Настройки → Безопасность** (Settings → Security). Grant Bluetooth permissions and start pairing.
3. Compare all three groups of characters on the two screens. Confirm on both devices only if they match exactly. If anything differs, cancel pairing.
4. Take a single heart rate reading on the watch. Once saved, it should appear in the phone’s history automatically. Bluetooth connectivity and Android background restrictions can delay delivery.

You can pause access or revoke trust under **Безопасность**. Pairing through the system Bluetooth settings alone does not grant access to your records.

## How a reading reaches the phone

1. The watch saves the reading in encrypted storage and queues the change.
2. When changes are pending, the watch looks for the phone’s Bluetooth Low Energy (BLE) service. It skips discovery when the queue is empty. Nearby devices may see the phone’s service advertisement.
3. The apps establish a mutually authenticated TLS 1.3 session over BLE GATT. After the initial code comparison, each app checks the other device’s key against the key it saved during pairing.
4. The phone acknowledges a batch only after the database transaction commits. If the acknowledgement is lost, the watch keeps the batch. The phone uses change IDs to recognize records it has already saved.

SQLCipher encrypts the database, and Android Keystore protects the keys. You choose where to save exports. CSV files contain plain text. For an encrypted local backup, use the protected archive option and select a folder on your device.

## Project layout

| Directory | Purpose |
| --- | --- |
| [watch](watch) | Health Services, background collection, single readings, and the watch UI |
| [phone](phone) | Overview, history, sleep editor, journal, and before-and-after comparisons |
| [core/analytics](core/analytics) and [core/model](core/model) | Time intervals, measurement quality, statistics, and edits |
| [core/storage](core/storage) and [core/vault](core/vault) | History, transactions, the delivery queue, and backups |
| [core/direct](core/direct), [core/transport](core/transport), and [core/protocol](core/protocol) | Pairing, background services, BLE, secure sessions, and acknowledgements |
| [checks/local-link](checks/local-link) | JVM simulations of data transfer using temporary keys |

## Building from source

You need JDK 17, Android SDK Platform 36, Build Tools 35.0.0, Bash, and Python 3. On Linux or WSL, set `ANDROID_HOME` to the SDK directory. The project includes the Gradle 8.13 Wrapper. On the first run, Gradle downloads dependencies from the repositories listed in [settings.gradle.kts](settings.gradle.kts).

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
bash scripts/test.sh
bash scripts/build.sh
```

If all dependencies are cached, append `--offline` to each script invocation. The test script runs JVM tests, BLE simulations with synthetic data, and Android Lint. The build script assembles both apps and checks their manifests, permissions, APK contents, and alignment.

| App | Version | Build output |
| --- | --- | --- |
| Phone | 0.6.138 | `phone/build/outputs/apk/direct/release/phone-direct-release-unsigned.apk` |
| Watch | 0.3.140 | `watch/build/outputs/apk/direct/release/watch-direct-release-unsigned.apk` |

Both apps require API level 33 or higher. The watch needs compatible sensors and Health Services. The phone must support BLE advertising. The availability and frequency of background readings vary by device.

Sign the release APKs with your own key. To update an existing installation, use the same signing key as before. This repository contains no signing keys or certificate fingerprints for migrating data from earlier builds.

## What the tests cover

The JVM tests cover interrupted connections, repeated delivery, and rejection of untrusted peers. They cannot measure battery drain or delivery latency on your hardware. The secure channel implementation has not undergone an independent audit.

Private Health is for personal tracking. Sleep labels and watch readings can be inaccurate.

## License

The Private Health source code is available under the [MIT License](LICENSE). Third-party components retain their own licenses.

### Third-party components

See the [version catalog](gradle/libs.versions.toml) for library versions. The [Apache 2.0 license](docs/licenses/Apache-2.0.txt), [Gradle notices](docs/licenses/Gradle-NOTICE.txt), and [SQLCipher for Android license](docs/licenses/SQLCipher-Android.txt) apply to their respective third-party components.

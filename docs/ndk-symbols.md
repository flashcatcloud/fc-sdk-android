# Android native symbol matching

The APK `build_id` identifies an app build. The ELF Build ID identifies a particular native
binary. A third-party library can keep the same ELF Build ID across many APK builds.
Use `llvm-readelf -n libexample.so` on the packaged and unstripped copies for the same ABI
to verify that their Build IDs match. Upload the unstripped copy with debug information.

## Event format

The NDK reporter captures images while unwinding the crashing process. On the next launch,
the SDK forwards the saved images, even if the app has been updated. The existing relative
PCs in `error.stack` are unchanged. A RUM error can include the following fields.

```json
{
  "error": {
    "stack": "0  pc 00000012  /data/base.apk!/lib/arm64-v8a/libexample.so\n",
    "binary_images": [
      {
        "name": "libexample.so",
        "uuid": "00112233445566778899aabbccddeeff01234567",
        "is_system": false,
        "arch": "arm64",
        "load_address": "0x7f123000"
      }
    ]
  }
}
```

For Android ELF images, `uuid` carries the complete lowercase hexadecimal GNU Build ID
in byte order, including any bytes after the first 16.
The SDK uses the ELF machine to report `arm`, `arm64`, `x86` or `x64`. It records each
load address once and reserves 16 KiB for complete image entries. IDs outside 16–64 bytes,
unreadable notes and unsupported images are skipped. If no images are available the field
is omitted. This feature does not change Java/Kotlin mapping files or upload tasks.

When multiple native threads crash together, the first handler to claim the report
collects the stack and images. Other threads leave those buffers untouched even when
crash beacons are disabled. They wait up to three seconds before handing off their
signal if the first handler is stuck. A timeout can still interrupt a stalled write.

Foreground crash beacons also send non-system images in `crash_binary_images` when space permits.
The optional list is omitted when it exceeds 2 KiB or cannot be parsed. The entire beacon,
including its shortened stack, stays within the existing 8 KiB limit. The full report on
the next launch reads the original images independently.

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
in byte order, including any bytes after the first 16. It is the Symbolicator `code_id`.
The SDK uses the ELF machine to report `arm`, `arm64`, `x86` or `x64`. It records each
load address once and reserves 16 KiB for complete image entries. IDs outside 16–64 bytes,
unreadable notes and unsupported images are skipped. If no images are available the field
is omitted. This feature does not change Java/Kotlin mapping files or upload tasks.

Foreground crash beacons also send non-system images in `crash_binary_images` when space permits.
The optional list is omitted when it exceeds 2 KiB or cannot be parsed. The entire beacon,
including its shortened stack, stays within the existing 8 KiB limit. The full report on
the next launch reads the original images independently.

## Backend rollout and verification

1. Forward the saved images to Android native enrichment. Match a frame by library basename
   and architecture. Resolve a unique Build ID within the authenticated account, derive the
   debug ID with the upload path's existing conversion, and use the frame's relative PC as is.
   If several distinct IDs match, leave that frame unresolved. The stack has no absolute PC
   to distinguish those images.
2. Use the exact APK mapping for legacy frames without an ID. If a known ID has no symbols,
   report the missing library, architecture and ID. Never substitute another build's same-named
   file. Include account, architecture and image identities in the stack cache key. Exclude
   randomized load addresses and keep shared symbols available while still referenced.
3. Upload symbols for APK A. Build APK B with a new APK ID and the same library. Without
   uploading symbols for B, verify the same crash resolves to the same function and source line.
   Then replace the library with a different Build ID under the same name and verify that its
   frames stay unresolved until the new symbols are uploaded. Repeat with another account
   to verify isolation.

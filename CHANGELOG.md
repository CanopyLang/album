# Changelog — canopy/album

## 2.0.0

- `Album.save` takes a `Native.Blob.Image` (canopy/native 0.2.0), the shared image handle
  (CONSOLIDATION W2-6), instead of a raw `Int`. Pass the handle from `Image.decode`,
  `Photos.pick` or `RestoreEngine.process` directly.
- Android encodes through the shared `CanopyBlobs.compressTo`; an unknown handle fails with
  `rejected` and removes the pending MediaStore entry. The MIME type and file extension come
  from the host's `CanopyImageCodec`.
- Requires canopy/native 0.2.0+.

**Migration:** `Album.save album (X.handleToInt h) fmt toMsg` becomes `Album.save album h fmt toMsg`.

# zstd-java

Java bindings for [Zstandard](https://github.com/facebook/zstd), for the JVM and Android.
It includes Meta's seekable format: compressed files that can be read from any position.

It started from [zstd-jni](https://github.com/luben/zstd-jni) 1.6.0-3 and fixes 30 bugs found in
it, among them JVM crashes, wrong data and memory leaks: see [the list](#fixed-bugs).

- Maven coordinates: `com.esamtrade:zstd`
- Java package and module: `com.esamtrade.zstd`
- Java 8+ (JNI), with an FFM implementation used automatically on Java 22+
- Android: minSdk 24 (Android 7.0)

## Seekable format

A seekable file is a series of independent zstd frames, followed by a table of their sizes. Any
zstd tool can decompress it. The table is written and read by Meta's C implementation.

```java
// Level 8, frames of 4 MiB. Both are optional: the defaults are 3 and 16 MiB.
try (var out = new ZstdSeekableOutputStream(FileChannel.open(file, CREATE_NEW, WRITE), 8, 4 * 1024 * 1024)) {
    out.write(data);
    out.flush(); // everything so far can be read from the file, also if the process dies
    out.sync();  // it is also on the disk, and survives a power loss
}

try (ZstdSeekableInputStream in = new ZstdSeekableInputStream(FileChannel.open(file))) {
    in.seek(1_000_000);
    int read = in.read(buffer);
}
```

- Sizes are of the data before compression. A seek decompresses from the start of a frame, so
  smaller frames make it faster, and compress a little less.
- `flush()` ends the current block, not the frame. It costs compression only when there is little
  data between two calls.
- The longest constructor also takes the block size, whether the table has a checksum per frame, and
  `endFramesOnFlush`: frames then end only at a flush, so that a record is never cut between two frames
  when you flush after whole records. Such frames exceed `frameSize` by what comes before that flush.
- The destination must be empty: the table describes the file from its first byte, so a file with
  something before that could not be read. A `FileOutputStream` can also be a pipe.
- The table is written on `close()`. After a crash, `ZstdSeekableOutputStream.repair(source, destination)`
  copies what is readable to a new file with a table.
- Damaged data gives an `IOException`. A frame is verified when it is read to its end, against its checksum
  if the table has them. A seek trusts the sizes in the table; reading the whole file verifies them too.
- One `read` gives data of one frame at most, so it may give less than asked, as with any stream.
- The source is any `SeekableByteChannel`. Both classes are channels too, besides being streams; the
  output one only appends.

## Compared with zstd-jni

This library started from [zstd-jni](https://github.com/luben/zstd-jni) 1.6.0-3, and has the same API
in another package. This section compares it with that version, the latest one on 23 December 2026.

### Fixed bugs

Each of these was reproduced with the official zstd-jni 1.6.0-3 jar, on Linux x86-64 with JDK 25.
They are in both implementations, JNI and FFM (used on Java 22+), unless one is named.

JVM crashes:

- A read-only direct buffer as destination was written to anyway, and a read-only mapping of a file
  crashed the JVM. Affected `Zstd.compress`, `Zstd.decompress`, `Zstd.trainFromBufferDirect`, the
  streaming methods of `ZstdCompressCtx` and `ZstdDecompressCtx`, and `ZstdDirectBufferCompressingStream`.
- A `SequenceProducer` written in Java crashed the JVM during `ZstdCompressCtx.compress` (FFM).
- With `setWorkers`, a write that failed left threads compressing. If another thread closed the
  `ZstdDictCompress` while `ZstdOutputStream.close()` ran, its memory was freed while they still used it.
- `Zstd.getDictIdFromFrameBuffer(null)` crashed the JVM (JNI).

Wrong data or wrong values:

- After an error, the streaming methods of `ZstdDecompressCtx` stayed in the damaged frame. The next call,
  with a valid frame, failed or returned wrong data without an error.
- After an error, the next read of `ZstdInputStream`, `ZstdBufferDecompressingStream` or
  `ZstdDirectBufferDecompressingStream` could return data again, with a part missing before it.
- `decompress(ByteBuffer, int)` of `Zstd` and `ZstdDecompressCtx`, given a size larger than the data,
  returned a buffer that did not end with the data: zeros followed, up to that size.
- `ZstdInputStream.reset()` reset the wrapped stream in the middle of decompression. The next reads
  repeated data or failed.
- With too few samples, `ZstdDictTrainer.trainSamples(true)` returned an empty dictionary, not an error.
- `Zstd.decompressedSize` returned -1 or -2 when the size is not known. Its documentation says 0.
- `Zstd.getFrameContentSize` returned 0, not an error, for an invalid frame without magic number.
- `getFrameContentSize`, `decompressedSize` and `findFrameCompressedSize` of `Zstd` returned -1 for a
  heap `ByteBuffer`, although they accept only direct ones.

Hangs and long pauses:

- `ZstdBufferDecompressingStream` and `ZstdDirectBufferDecompressingStream`: with an empty source, or one
  that ends inside the first frame header, the loop `while (in.hasRemaining()) in.read(target)` never ended.
- `ZstdInputStream.available()` returned 1 when there was nothing left to read. A `BufferedInputStream`
  around it then waited for more data, and did not return what it had.
- Compressing from an array or a heap buffer stopped all the other threads at the next garbage
  collection, until the call to zstd ended (FFM). Compressing 24 MiB at level 19 delayed a `System.gc()`
  by 32 seconds. `Zstd.findFrameCompressedSize` of a large array did the same.
- A subclass of a `*NoFinalizer` stream with a field named like an internal one, for example `consumed`
  or `srcPos`, could loop forever or fail (JNI). A subclass of `ZstdDictCompress` with a field named
  `nativePtr` could not be created.

Leaks:

- `ZstdDirectBufferCompressingStream` was not closed by its finalizer, although its documentation says
  that finalizers are on by default. An abandoned stream leaked its native memory.
- A dictionary finalized while a stream still used it was never freed.
- After `setDict(byte[])` replaced a `ZstdDictCompress` or `ZstdDictDecompress`, the old dictionary could
  not be closed until the stream was. With `ZstdDirectBufferCompressingStream` it could never be closed.
- The dictionaries that `ZstdInputStream` got after `setRefMultipleDDicts(true)` could not be closed until
  the stream was, also after `setRefMultipleDDicts(false)` or `setDict(byte[])` had dropped them.
- A closed `ZstdDirectBufferCompressingStreamNoFinalizer` accepted a dictionary, which could then never
  be closed.
- `ZstdOutputStream.close()` did not close the wrapped stream when the last write failed.
- `ZstdInputStream.close()` did not close the wrapped stream when `BufferPool.release` failed. The
  constructors of both streams leaked native memory when `BufferPool.get` returned null.
- `ZstdCompressCtx.registerSequenceProducer`: if `getFunctionPointer` failed, the new state was never
  freed. If `createState` threw an `Error`, the state of the previous producer was freed but still used.

Settings ignored, and valid calls refused:

- `ZstdCompressCtx.setLong` with a value above 27 turned long distance matching off, without an error.
- `setChecksum`, `setMagicless`, `setContentSize`, `setDictID` and `setLong` of `ZstdCompressCtx`, and
  `setMagicless` of `ZstdDecompressCtx`, did nothing when called inside a frame, without an error.
- After a compression that failed because the destination was too small, `ZstdCompressCtx.setChecksum`
  was ignored, and `setWorkers` was refused.
- `ZstdOutputStream.flush()` did not flush the wrapped stream when there was no open frame.
- An empty mapped file could not be compressed with `Zstd.compress` or `ZstdCompressCtx`: the error was
  "not enough memory" (JNI).
- `Zstd.searchLengthMin()` and `Zstd.searchLengthMax()` threw `UnsatisfiedLinkError`.

### Added

- `ZstdSeekableOutputStream` and `ZstdSeekableInputStream`, for Meta's seekable format. Both are also a
  `SeekableByteChannel`. The output has `flush()`, `sync()` to put the data on the disk, and `repair` for a
  file left without its table by a crash.
- A coverage check in the build: it fails if a line or a branch of the Java code, JNI or FFM, has no test.

### Moving from zstd-jni

What to change:

- Coordinates: `com.github.luben:zstd-jni` becomes `com.esamtrade:zstd`. The classifiers for one platform
  keep their names, such as `linux_amd64`.
- Package: `com.github.luben.zstd` becomes `com.esamtrade.zstd`.
- Java module: `com.github.luben.zstd_jni` becomes `com.esamtrade.zstd`. The OSGi bundle
  `com.github.luben.zstd-jni` also becomes `com.esamtrade.zstd`.
- Native library: `libzstd-jni-<version>` becomes `libzstd-java-<version>`. The system properties
  `ZstdNativePath` and `ZstdTempFolder` keep their names, but `ZstdNativePath` must point to the new library.

What is not supported:

- AIX (`ppc64`): there is no native library for it.
- Android before 7.0: minSdk is 24, and 21 in zstd-jni.

What is stricter:

- A read-only destination throws `IllegalArgumentException`. So does a heap buffer given to
  `Zstd.getDictIdFromFrameBuffer`, `getFrameContentSize`, `decompressedSize` or `findFrameCompressedSize`.
- A setting of a context that cannot change inside a frame throws `ZstdException`. So does
  `ZstdCompressCtx.setLong` above `Zstd.windowLogMax()`.
- `ZstdDictTrainer.trainSamples(true)` throws `ZstdException` when there are too few samples.
- A buffer stream throws `ZstdIOException` when its source ends inside a frame header.
- After an error in the data, every later read of a decompressing stream fails too. `ZstdInputStream` can
  be used again after `resetSession`.
- `reset()` of `ZstdInputStream` throws `IOException`, and `available()` can return 0.
- `setDict` on a closed direct compressing stream throws `IllegalStateException`.

## Building

The zstd sources are a git submodule of [facebook/zstd](https://github.com/facebook/zstd):

```bash
git clone --recurse-submodules https://github.com/eSAMTrade/zstd-java.git
git submodule update --init   # in a clone made without it
```

Requires JDK 22 or newer and `gcc`. The Android library is built only when an Android SDK is
configured (`ANDROID_HOME` or `local.properties`).

```bash
./gradlew build                     # compile and test
./gradlew coverage coverageFfm      # fails if a line or a branch of the Java code has no test
./gradlew :android:assembleRelease  # AAR
```

`compileNative` builds the library for the host. Cross builds take `-PtargetOs`, `-PtargetArch`
and the `CC` environment variable; Windows x86 also needs `-PjniHome`, a JDK which has that port, such as
11. Libraries built elsewhere go in `jvm/build/native/<os>/<arch>/`.

Releases are described in [PUBLISHING.md](PUBLISHING.md).

## Updating zstd

```bash
git -C third_party/zstd fetch --depth 1 origin tag v1.6.1
git -C third_party/zstd checkout v1.6.1
./gradlew build
```

Then set the new version in the `version` file, and commit it together with the submodule.

## Credits

Based on [zstd-jni](https://github.com/luben/zstd-jni). See [LICENSE](LICENSE) and
[licenses/](licenses/).

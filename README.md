# zstd-java

Java bindings for [Zstandard](https://github.com/facebook/zstd), for the JVM and Android.
It includes Meta's seekable format: compressed files that can be read from any position.

It started from [zstd-jni](https://github.com/luben/zstd-jni) 1.6.0-3 and fixes 30 bugs found in
it, among them JVM crashes, wrong data and memory leaks: see [the list](#fixed-bugs).

- Maven coordinates: `com.esamtrade:zstd`
- Java package and module: `com.esamtrade.zstd`
- Java 8+ (JNI), with an FFM implementation used automatically on Java 22+
- Android: minSdk 24 (Android 7.0)

## Settings

Every setting of a stream or a context is given to its constructor, and cannot change afterwards.
The short constructors, such as `new ZstdOutputStream(out)`, `new ZstdOutputStream(out, 8)` and
`new ZstdCompressCtx(8)`, cover the common cases. For everything else there are two options classes,
each with a builder:

```java
ZstdCompressOptions compress = ZstdCompressOptions.builder()
    .level(8)
    .workers(4)
    .dict(dictionary)          // a byte[], or a ZstdDictCompress
    .build();
ZstdDecompressOptions decompress = ZstdDecompressOptions.builder()
    .dict(dictionary)          // or dicts(a, b): the ID in each frame chooses one
    .windowLogMax(30)          // accept windows of up to 2^30 bytes, instead of 2^27
    .build();

try (ZstdOutputStream out = new ZstdOutputStream(target, compress)) {
    out.write(data);
}
try (ZstdInputStream in = new ZstdInputStream(source, decompress)) {
    int read = in.read(buffer);
}
try (ZstdCompressCtx ctx = new ZstdCompressCtx(compress)) {
    byte[] frame = ctx.compress(data);
}
```

- Options cannot change, so any number of streams and contexts, on any threads, can share them.
- The builder copies a `byte[]` dictionary. Calling a method twice keeps the last value. To say "none",
  do not call the method: `null` throws `NullPointerException`.
- A prepared dictionary is not copied. A stream or context holds it until it is closed, and closing
  the dictionary before that throws `IllegalStateException`.
- The constructor checks the values against the limits of zstd, and throws `ZstdException` for a
  context and `ZstdIOException` for a stream. zstd moves some values, such as the level, into range.
- Two things belong to a stream only, so they are arguments of its constructor:
  `new ZstdOutputStream(out, options, closeFrameOnFlush)` and
  `new ZstdInputStream(in, options, continuous)`.
- What changes for each frame stays a method: `ZstdCompressCtx.setPledgedSrcSize`, `reset()` of the
  contexts and `ZstdInputStream.resetSession`. They keep the settings.

## Checksums

A checksum is added by default, by every stream, context and one-shot `Zstd.compress` method, with or
without a dictionary. It takes 4 bytes per frame. To leave it out, use `checksum(false)`, or a method
that has a `checksumFlag` argument.

- Every decompressor verifies the checksum of a frame that has one. There is no option to skip that.
- It is verified at the end of the frame. A stream gives out data before that, so trust what you read
  from a frame only once all of the frame was read without an error. A `continuous` stream does not
  reach the end of an unfinished frame.
- A frame without a checksum, for example from zstd-jni with its defaults, is read as it is.
- `ZstdSeekableOutputStream` also writes by default the checksum of each frame in its table, besides the
  one at the end of the frame, so plain zstd readers and the seekable one both notice damage.

For data kept for a long time, keep the checksum on, and also store a strong hash, such as SHA-256, of
the whole data, apart from it. The checksum of zstd has 32 bits and covers one frame: it does not show
that whole frames are missing, repeated or in another order, and it does not protect against a change
made on purpose. Keep the dictionary too: without it, the data cannot be read.

## Seekable format

A seekable file is a series of independent zstd frames, followed by a table of their sizes. Any
zstd tool can decompress it. The table is written and read by Meta's C implementation.

```java
// Level 8, frames of at least 4 MiB; with true, a frame ends only at a flush.
// The defaults are level 3 and frames of exactly 16 MiB.
try (var out = new ZstdSeekableOutputStream(FileChannel.open(file, CREATE_NEW, WRITE), 8, 4 * 1024 * 1024, true)) {
    out.write(records); // whole records, so that the flush does not cut one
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
- The last argument in the example is `waitForFlushToCloseFrame`. If it is `true`, a frame ends at the
  first flush that finds at least `frameSize` of data in it, or at the largest frame size, 1 GiB. When you
  flush after whole records, no record is cut between two frames. Such frames exceed `frameSize` by what
  comes before that flush. If it is `false`, which the constructors without this argument use, a frame
  ends at exactly `frameSize`, also in the middle of a record.
- The longest constructor also takes the block size and whether there are [checksums](#checksums).
- The destination must be empty: the table describes the file from its first byte, so a file with
  something before that could not be read. A `FileOutputStream` can also be a pipe.
- The table is written on `close()`. After a crash, [`repair`](#repair) writes what is readable to a new
  file with a table.
- Unless you turn [checksums](#checksums) off, every finished frame ends with its own. A file that a
  crash left without its table is still verified, by any zstd tool and by `repair`.
- Damaged data gives an `IOException`. A frame is verified when it is read to its end, against the checksums
  that it has. A seek trusts the sizes in the table; reading the whole file verifies them too.
- One `read` gives data of one frame at most, so it may give less than asked, as with any stream.
- The source is any `SeekableByteChannel`. Both classes are channels too, besides being streams; the
  output one only appends.

### Repair

`ZstdSeekableOutputStream.repair(source, destination, mode)` reads a damaged or unfinished file, writes
what it can to `destination`, and reports what was wrong. The source is only read.

A frame is **damaged** if it is finished, but its checksum is wrong or it cannot be decompressed to its
end. The last frame is **cut** if the file ends inside it. What decompresses of it is kept in every mode,
unless `STOP_AT_DAMAGED` stopped before it.

| Mode | Written from a damaged frame | Frames after it | Use it to |
|---|---|---|---|
| `SKIP_DAMAGED` (default) | nothing | recovered | keep all the data that is not known to be wrong |
| `STOP_AT_DAMAGED` | nothing | not written | keep only what comes before the first damage, without a gap |
| `KEEP_DAMAGED` | what decompresses | recovered | look at the bad data, or salvage what you can of it |

With `KEEP_DAMAGED`, wrong data gets a new, valid checksum in the repaired file. The report is then the
only trace of it: keep it with the file.

```java
try (FileChannel source = FileChannel.open(damaged);
     var destination = new ZstdSeekableOutputStream(FileChannel.open(repaired, CREATE_NEW, WRITE))) {
    ZstdRepairResult result = ZstdSeekableOutputStream.repair(source, destination, ZstdRepairMode.SKIP_DAMAGED);
    for (ZstdRepairResult.DamagedRange range : result.getDamagedRanges()) {
        System.out.println("damaged: " + range.getSourceSize() + " bytes at " + range.getSourcePosition()
            + " of the old file, at " + range.getDataPosition() + " of the repaired data");
    }
    System.out.println(result.getRecoveredSize() + " bytes recovered, " + result.getVerifiedSize() + " verified"
        + (result.isLastFrameCut() ? ", the last frame was cut" : ""));
}
```

- `getRecoveredSize()` is the data written. `getVerifiedSize()` is the part of it that a checksum
  confirmed: not a cut frame, not kept damaged data, and not frames without a checksum.
- `getDataSize()` of a range is what was kept of it: 0 unless the mode is `KEEP_DAMAGED`.
- A source that has data but no frame gives a `ZstdIOException`; an empty one gives an empty report.
  Errors of the source and the destination are thrown, not reported as damage.
- `repair(source, destination)` is `SKIP_DAMAGED`. It returned the number of bytes before; now that is
  `getRecoveredSize()`.

Limits:

- A damaged header can hide where the next frame starts. A good seek table tells it, but after a crash
  there is none, and `repair` has to search. Good frames can then fall in the damaged range before them.
  After many damaged headers, they are found again only by a checksum, or where more than 128 KiB of
  frames have no damaged header. Close to the end of the file they can even seem to be the data of a cut
  frame: no range is reported, only `isLastFrameCut()`.
- If the data itself contains zstd files, such a search can, in rare cases, take a frame of that data for
  one of the file. This needs a damaged header: a file that was only cut is recovered as it was written.
- If bytes are missing or were added, or more was appended after a cut frame, one such place is enough: the
  good frames after it are found again only by a checksum, or if more than 128 KiB of them follow.
  Otherwise they are all in the damaged range, also if the file has a seek table.
- The search ends after work of some hundred times the size of the file, and the rest is one damaged
  range. This takes a file made for it, or thousands of damaged places in frames of a few bytes.
- Damage in the seek table alone loses no data. The table is then reported as one damaged range at the end
  of the file, as a cut frame, or not at all.
- Data that is made to look like the end of a file, with a seek table that fits its position, can deceive
  `repair`: it then takes frames of that data for those of the file, also if nothing is damaged.
- Data without a checksum of its own is never counted as verified.
- Zeros after the last whole frame are not reported.
- A frame that has no error before the zeros at the end of the file counts as cut, not as damaged.

## Compared with zstd-jni

This library started from [zstd-jni](https://github.com/luben/zstd-jni) 1.6.0-3. It has the same
classes in another package, but settings are given to the constructors, not changed by setters. This
section compares it with that version, the latest one on 23 December 2026.

### Fixed bugs

Each of these was reproduced with the official zstd-jni 1.6.0-3 jar, on Linux x86-64 with JDK 25.
They are in both implementations, JNI and FFM (used on Java 22+), unless one is named. The names are
those of zstd-jni: its setters are [replaced](#moving-from-zstd-jni) here.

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
- `ZstdCompressOptions` and `ZstdDecompressOptions`: [settings](#settings) that cannot change, given to
  the constructor.
- [Checksums](#checksums) by default.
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

Setters are replaced by the methods of the builders:

| zstd-jni | Here |
|---|---|
| `setLevel`, `setChecksum`, `setContentSize`, `setDictID`, `setWorkers` | `level`, `checksum`, `contentSize`, `dictID`, `workers` |
| `setOverlapLog`, `setJobSize`, `setTargetLength`, `setStrategy` | `overlapLog`, `jobSize`, `targetLength`, `strategy` |
| `setMinMatch`, `setSearchLog`, `setChainLog`, `setHashLog`, `setWindowLog` | `minMatch`, `searchLog`, `chainLog`, `hashLog`, `windowLog` |
| `setLong`, `setEnableLongDistanceMatching` | `longDistance`, `longDistanceMatching` |
| `setMagicless` | `magicless`, in both options classes |
| `registerSequenceProducer`, `setSequenceProducerFallback` | `sequenceProducer`, `sequenceProducerFallback` |
| `setSearchForExternalRepcodes`, `setValidateSequences` | `searchForExternalRepcodes`, `validateSequences` |
| `setDict`, `loadDict` | `dict`; `dicts` for a `ZstdDictDecompress` |
| `setRefMultipleDDicts(true)` | `dicts(first, second)` |
| `setLongMax` | `windowLogMax` |
| `setCloseFrameOnFlush`, `setContinuous` | arguments of the stream constructors |
| `setFinalize(false)` | the `*NoFinalizer` class |
| `set*`, `loadDict*` and `loadFastDict*` methods of `Zstd` that take a native pointer, and `Zstd.registerSequenceProducer(long, long, long)` | removed |

What behaves differently:

- [Checksums](#checksums) are on by default. Compressed data is 4 bytes longer per frame than with the
  defaults of zstd-jni. Use `checksum(false)` where the output must be the same byte for byte.
- `reset()` of `ZstdCompressCtx` and `ZstdDecompressCtx` starts a new frame and keeps all the settings,
  also the dictionary. In zstd-jni it also removes them.

What is not supported:

- AIX (`ppc64`): there is no native library for it.
- Android before 7.0: minSdk is 24, and 21 in zstd-jni.

What is stricter:

- A read-only destination throws `IllegalArgumentException`. So does a heap buffer given to
  `Zstd.getDictIdFromFrameBuffer`, `getFrameContentSize`, `decompressedSize` or `findFrameCompressedSize`.
- A `longDistance` above `Zstd.windowLogMax()` is refused with an exception.
- `ZstdDictTrainer.trainSamples(true)` throws `ZstdException` when there are too few samples.
- A buffer stream throws `ZstdIOException` when its source ends inside a frame header.
- After an error in the data, every later read of a decompressing stream fails too. `ZstdInputStream` can
  be used again after `resetSession`.
- `reset()` of `ZstdInputStream` throws `IOException`, and `available()` can return 0.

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

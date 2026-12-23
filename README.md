# zstd-java

Java bindings for [Zstandard](https://github.com/facebook/zstd), for the JVM and Android.
It includes Meta's seekable format: compressed files that can be read from any position.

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
- The table is written on `close()`. After a crash, `ZstdSeekableOutputStream.repair(source, destination)`
  copies what is readable to a new file with a table.
- The source is any `SeekableByteChannel`. Both classes are channels too, besides being streams; the
  output one only appends.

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
./gradlew :android:assembleRelease  # AAR
```

`compileNative` builds the library for the host. Cross builds take `-PtargetOs`, `-PtargetArch`
and the `CC` environment variable. Libraries built elsewhere go in `jvm/build/native/<os>/<arch>/`.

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

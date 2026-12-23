package com.esamtrade.zstd

import org.scalatest.flatspec.AnyFlatSpec

import java.io._
import java.nio.{Buffer, ByteBuffer, ByteOrder}
import java.nio.channels._
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.Arrays
import scala.util.{Random, Using}

/** Black box tests of the seekable format: JSON goes in through the public API, and what comes out is
  * checked as bytes, with a reader of the format written here, and read back through the public API. */
class ZstdSeekableSpec extends AnyFlatSpec {

  private val K         = 1024
  private val BlockSize = 128 * K
  private val FrameSize = 300 * K // two blocks and a partial one
  private val Levels    = List(1, Zstd.maxCompressionLevel())

  // ---------------------------------------------------------------- data

  /** A JSON array of exactly the given size: order book updates, then padding inside the last string. */
  private def json(size: Int): Array[Byte] = {
    val random = new Random(1)
    val text   = new StringBuilder("[")
    var revision = 1
    while (text.length < size - 200) {
      text ++= s"""{"contractId":${1000 + random.nextInt(50)},"revision":$revision,"side":"BUY","price":${5000 + random.nextInt(300)},"qty":${1 + random.nextInt(200)},"state":"ACTIVE"},\n"""
      revision += 1
    }
    text ++= "{\"end\":\""
    text ++= "x" * (size - text.length - 3)
    text ++= "\"}]"
    val bytes = text.toString.getBytes(UTF_8)
    assert(bytes.length == size)
    bytes
  }

  private def line(i: Int): String = s"""{"contractId":${1000 + i % 50},"revision":$i,"price":${5000 + i * 7919 % 300}}""" + "\n"

  // ---------------------------------------------------------------- an independent reader of the format

  private case class Frame(compressed: Array[Byte], dataSize: Int, checksum: Option[Int]) {
    lazy val data: Array[Byte] = decompressAll(compressed)

    /** Number of blocks, from the block headers of the zstd frame. */
    lazy val blocks: Int = {
      val b = ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN)
      assert(b.getInt() == 0xFD2FB528)
      val descriptor    = b.get() & 0xFF
      val singleSegment = (descriptor >> 5) & 1
      val contentSize   = descriptor >> 6 match { case 0 => singleSegment; case n => 1 << n }
      skip(b, (1 - singleSegment) + Array(0, 1, 2, 4)(descriptor & 3) + contentSize)
      var count = 0
      var last  = false
      while (!last) {
        val header = (b.get() & 0xFF) | (b.get() & 0xFF) << 8 | (b.get() & 0xFF) << 16
        last = (header & 1) == 1
        val isRle = ((header >> 1) & 3) == 1
        skip(b, if (isRle) 1 else header >> 3)
        count += 1
      }
      if ((descriptor & 4) != 0) skip(b, 4)
      assert(!b.hasRemaining, "the frame ends where the seek table says")
      count
    }
  }

  // Through Buffer: ByteBuffer has its own position(int) only since Java 9.
  private def skip(b: Buffer, count: Int): Unit = b.position(b.position() + count)

  /** Splits a file into its frames, by the seek table at its end. */
  private def parse(file: Array[Byte]): List[Frame] = {
    val b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
    assert(b.getInt(file.length - 4) == 0x8F92EAB1, "seek table end mark")
    val hasChecksum = (b.get(file.length - 5) & 0x80) != 0
    val count       = b.getInt(file.length - 9)
    val entrySize   = if (hasChecksum) 12 else 8
    val tableStart  = file.length - 9 - count * entrySize - 8
    assert(b.getInt(tableStart) == 0x184D2A5E, "seek table start mark")
    assert(b.getInt(tableStart + 4) == file.length - tableStart - 8)
    skip(b, tableStart + 8)
    var start = 0
    val frames = List.fill(count) {
      val compressed = b.getInt()
      val data       = b.getInt()
      val frame = Frame(Arrays.copyOfRange(file, start, start + compressed), data,
        if (hasChecksum) Some(b.getInt()) else None)
      start += compressed
      frame
    }
    assert(start == tableStart, "the frames fill the file up to the seek table")
    frames
  }

  /** With the plain zstd stream, which knows nothing about seek tables. */
  private def decompressAll(file: Array[Byte], continuous: Boolean = false): Array[Byte] =
    Using.resource(new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(file)).setContinuous(continuous))(readAll)

  private def readAll(in: InputStream): Array[Byte] = {
    val out    = new ByteArrayOutputStream
    val buffer = new Array[Byte](10000)
    Iterator.continually(in.read(buffer)).takeWhile(_ >= 0).foreach(out.write(buffer, 0, _))
    out.toByteArray
  }

  // ---------------------------------------------------------------- helpers

  private val DefaultFrameSize = 16 * 1024 * K

  private def compress(data: Array[Byte], frameSize: Int = DefaultFrameSize, level: Int = 3, writeSize: Int = 1000,
      blockSize: Int = 0, checksum: Boolean = false): Array[Byte] = {
    val bytes = new ByteArrayOutputStream
    Using.resource(new ZstdSeekableOutputStream(bytes, level, frameSize, blockSize, checksum, false)) { out =>
      for (from <- data.indices by writeSize) out.write(data, from, math.min(writeSize, data.length - from))
    }
    bytes.toByteArray
  }

  /** Any storage can be a source; this one also counts what is read from it, and may give little at a time. */
  private class MemorySource(bytes: Array[Byte], maxRead: Int = Int.MaxValue) extends SeekableByteChannel {
    private var at = 0L
    var bytesRead  = 0L
    var closed     = false
    def size(): Long                            = bytes.length.toLong
    def position(): Long                        = at
    def position(to: Long): SeekableByteChannel = { at = to; this }
    def isOpen: Boolean                         = !closed
    def close(): Unit                           = closed = true
    def write(src: ByteBuffer): Int             = throw new NonWritableChannelException
    def truncate(size: Long): SeekableByteChannel = throw new NonWritableChannelException
    def read(dst: ByteBuffer): Int = {
      val count = List(dst.remaining.toLong, maxRead.toLong, bytes.length - at).min.toInt
      if (count <= 0) -1
      else {
        dst.put(bytes, at.toInt, count)
        at += count
        bytesRead += count
        count
      }
    }
  }

  private def open(file: Array[Byte]) = new ZstdSeekableInputStream(new MemorySource(file))

  private def readAt(in: ZstdSeekableInputStream, position: Long, size: Int): Array[Byte] = {
    in.seek(position)
    val result = new Array[Byte](size)
    new DataInputStream(in).readFully(result)
    result
  }

  private def withFile[A](body: Path => A): A = {
    val file = Files.createTempFile("zstd-seekable", ".zst")
    try body(file)
    finally Files.delete(file)
  }

  private def openForWrite(file: Path) = FileChannel.open(file, StandardOpenOption.WRITE)

  private def same(actual: Array[Byte], expected: Array[Byte]): Unit =
    assert(Arrays.equals(actual, expected), s"${actual.length} bytes read, ${expected.length} expected, or they differ")

  // ---------------------------------------------------------------- frames and blocks

  // name, size of the JSON, expected data in each frame
  private val layouts = List(
    ("a JSON smaller than a block, in one frame", 50 * K, List(50 * K)),
    ("a JSON of 4 blocks, in a frame of 300 KiB and the rest", 4 * BlockSize, List(300 * K, 212 * K)),
    ("a JSON of 3 frames, each of 2 full blocks and a partial one", 900 * K, List(300 * K, 300 * K, 300 * K)),
    ("a JSON of 3 frames, the last one smaller than a block", 650 * K, List(300 * K, 300 * K, 50 * K)),
  )

  for (level <- Levels; (name, size, frameSizes) <- layouts)
    s"Seekable zstd at level $level" should s"write and read back $name" in {
      val data   = json(size)
      val file   = compress(data, FrameSize, level)
      val frames = parse(file)

      assert(file.length < data.length / 5, "the JSON is compressed")
      assert(frames.map(_.dataSize) == frameSizes)
      // At least one block per 128 KiB started; zstd may split them further.
      val fullBlocks = frameSizes.map(n => (n + BlockSize - 1) / BlockSize)
      info(s"${file.length} bytes, blocks per frame: ${frames.map(_.blocks).mkString(", ")}")
      if (level == 1) assert(frames.map(_.blocks) == fullBlocks)
      else frames.map(_.blocks).zip(fullBlocks).foreach { case (actual, least) => assert(actual >= least) }

      // Every frame stands alone, and any zstd reader can read the whole file.
      same(frames.flatMap(_.data).toArray, data)
      same(decompressAll(file), data)

      Using.resource(open(file)) { in =>
        assert(in.size == size)
        assert(in.getFrameCount == frameSizes.size)
        assert(frameSizes.indices.map(in.getFrameSize(_).toInt).toList == frameSizes)
        assert(frameSizes.indices.map(in.getFrameStart(_).toInt).toList == frameSizes.scanLeft(0)(_ + _).init)
        same(readAll(in), data)
        assert(in.read() == -1)
        // Around every frame and block border, last to first so that every read goes back, then at random.
        val borders = (0 to size by BlockSize) ++ frameSizes.scanLeft(0)(_ + _)
        val random  = new Random(2)
        val starts  = borders.sorted.reverse.map(_ - 50) ++ List.fill(50)(random.nextInt(size))
        for (start <- starts.map(_.max(0).min(size - 1))) {
          val count = math.min(100, size - start)
          same(readAt(in, start, count), Arrays.copyOfRange(data, start, start + count))
        }
      }
    }

  it should "have the same content whatever the size of the writes" in {
    val data  = json(650 * K)
    val files = List(1, 7919, data.length).map(n => compress(data, FrameSize, writeSize = n))
    files.foreach { file =>
      assert(parse(file).map(_.dataSize) == List(300 * K, 300 * K, 50 * K))
      same(decompressAll(file), data)
    }
  }

  "The block size" should "be configurable" in {
    val data   = json(300 * K)
    val blocks = List(128, 64, 32, 1).map { size =>
      val file = compress(data, FrameSize, level = 1, blockSize = size * K)
      Using.resource(open(file))(in => same(readAll(in), data))
      parse(file).map(_.blocks)
    }
    // When the last block is full, zstd ends the frame with an empty one: 300 + 1.
    assert(blocks == List(List(3), List(5), List(10), List(301)))
  }

  "Settings out of range" should "be refused" in {
    val bytes = new ByteArrayOutputStream
    assertThrows[IllegalArgumentException](new ZstdSeekableOutputStream(bytes, Zstd.maxCompressionLevel() + 1))
    assertThrows[IllegalArgumentException](new ZstdSeekableOutputStream(bytes, 3, -1))
    assertThrows[IllegalArgumentException](new ZstdSeekableOutputStream(bytes, 3, (1 << 30) + 1))
    assertThrows[IllegalArgumentException](new ZstdSeekableOutputStream(bytes, 3, 0, 1023, false, false))
    assertThrows[IllegalArgumentException](new ZstdSeekableOutputStream(bytes, 3, 0, 128 * K + 1, false, false))
  }

  "The defaults" should "be level 3, frames of 16 MiB and no checksums; 0 should mean what it does in C" in {
    val data = json(17 * 1024 * K)
    def write(open: OutputStream => ZstdSeekableOutputStream) = {
      val bytes = new ByteArrayOutputStream
      Using.resource(open(bytes))(_.write(data))
      bytes.toByteArray
    }
    val file   = write(new ZstdSeekableOutputStream(_))
    val frames = parse(file)
    assert(frames.map(_.dataSize) == List(DefaultFrameSize, 1024 * K))
    assert(frames.forall(_.checksum.isEmpty))
    same(write(new ZstdSeekableOutputStream(_, 3)), file)
    same(write(new ZstdSeekableOutputStream(_, 0, DefaultFrameSize)), file)
    same(write(out => new ZstdSeekableOutputStream(Channels.newChannel(out))), file)
    same(write(out => new ZstdSeekableOutputStream(Channels.newChannel(out), 3)), file)
    same(write(new ZstdSeekableOutputStream(_, 3, DefaultFrameSize, 0, false, false)), file)
    same(write(out => new ZstdSeekableOutputStream(Channels.newChannel(out), 3, DefaultFrameSize, BlockSize, false, false)), file)
    assert(parse(write(new ZstdSeekableOutputStream(_, 3, 0))).map(_.dataSize) == List(data.length))
  }

  // ---------------------------------------------------------------- flush, endFrame, sync

  "A full block" should "be written without a flush, and the rest only by a flush" in {
    val data  = json(BlockSize + 1000)
    val bytes = new ByteArrayOutputStream
    def readable = decompressAll(bytes.toByteArray, continuous = true).length
    Using.resource(new ZstdSeekableOutputStream(bytes)) { out =>
      out.write(data, 0, BlockSize - 1)
      assert(readable == 0)
      out.write(data, BlockSize - 1, 1001)
      assert(readable == BlockSize)
      out.flush()
      assert(readable == data.length)
    }
    same(decompressAll(bytes.toByteArray), data)
  }

  "flush" should "make every write readable and leave the frames as they are" in {
    val data  = json(650 * K)
    val bytes = new ByteArrayOutputStream
    Using.resource(new ZstdSeekableOutputStream(bytes, 3, FrameSize)) { out =>
      for (from <- data.indices by 20000) {
        val count = math.min(20000, data.length - from)
        out.write(data, from, count)
        out.flush()
        same(decompressAll(bytes.toByteArray, continuous = true), Arrays.copyOf(data, from + count))
      }
    }
    val frames = parse(bytes.toByteArray)
    assert(frames.map(_.dataSize) == List(300 * K, 300 * K, 50 * K))
    same(frames.flatMap(_.data).toArray, data)
  }

  it should "write nothing without new data" in {
    val bytes = new ByteArrayOutputStream
    Using.resource(new ZstdSeekableOutputStream(bytes)) { out =>
      out.flush()
      assert(bytes.size == 0)
      out.write(json(1000))
      out.flush()
      val size = bytes.size
      for (_ <- 1 to 1000) out.flush()
      assert(bytes.size == size)
    }
  }

  "endFramesOnFlush" should "never cut a record between two frames" in {
    val lines = (1 to 20000).map(line)
    val bytes = new ByteArrayOutputStream
    Using.resource(new ZstdSeekableOutputStream(bytes, 3, FrameSize, 0, false, true)) { out =>
      lines.zipWithIndex.foreach { case (text, i) =>
        out.write(text.getBytes(UTF_8))
        if (i % 100 == 99) out.flush()
      }
    }
    val frames = parse(bytes.toByteArray)
    assert(frames.size > 2)
    frames.init.foreach(f => assert(f.dataSize >= FrameSize && f.dataSize < FrameSize + 100 * 60))
    frames.foreach { f =>
      assert(f.data.head == '{')
      assert(f.data.last == '\n')
    }
    same(frames.flatMap(_.data).toArray, lines.mkString.getBytes(UTF_8))
  }

  "endFrame" should "end a frame early, once" in {
    val bytes = new ByteArrayOutputStream
    Using.resource(new ZstdSeekableOutputStream(bytes)) { out =>
      out.endFrame()
      out.write(json(1000))
      out.endFrame()
      out.endFrame()
      out.write(json(2000))
    }
    assert(parse(bytes.toByteArray).map(_.dataSize) == List(1000, 2000))
  }

  "sync" should "put the data in the file, for a channel and for a FileOutputStream" in withFile { file =>
    val data = json(200 * K)
    def check(out: ZstdSeekableOutputStream) = {
      Using.resource(out) { _ =>
        out.write(data)
        out.sync()
        same(decompressAll(Files.readAllBytes(file), continuous = true), data)
        out.sync()
      }
      Using.resource(new ZstdSeekableInputStream(FileChannel.open(file)))(in => same(readAll(in), data))
    }
    check(new ZstdSeekableOutputStream(new FileOutputStream(file.toFile)))
    Files.write(file, Array.emptyByteArray)
    check(new ZstdSeekableOutputStream(openForWrite(file)))
  }

  it should "be refused when the output is not a file" in {
    val out = new ZstdSeekableOutputStream(new ByteArrayOutputStream)
    assertThrows[UnsupportedOperationException](out.sync())
    out.close()
  }

  // ---------------------------------------------------------------- channels

  "The streams" should "work as channels, with heap and direct buffers" in {
    val data  = json(650 * K)
    val bytes = new ByteArrayOutputStream
    val out: SeekableByteChannel = new ZstdSeekableOutputStream(Channels.newChannel(bytes), 3, FrameSize)
    val direct = ByteBuffer.allocateDirect(400 * K).order(ByteOrder.LITTLE_ENDIAN)
    direct.put(data, 0, 400 * K)
    (direct: Buffer).flip()
    assert(out.write(direct) == 400 * K)
    assert(!direct.hasRemaining)
    assert(out.write(ByteBuffer.wrap(data, 400 * K, 250 * K)) == 250 * K)
    assert(out.position == data.length && out.size == data.length)
    assert(out.position(data.length) eq out)
    assertThrows[UnsupportedOperationException](out.position(0))
    assertThrows[UnsupportedOperationException](out.truncate(10))
    assertThrows[NonReadableChannelException](out.read(ByteBuffer.allocate(1)))
    assert(out.isOpen)
    out.close()
    assert(!out.isOpen)
    assertThrows[ClosedChannelException](out.position)
    assertThrows[ClosedChannelException](out.write(ByteBuffer.allocate(1)))
    assert(parse(bytes.toByteArray).map(_.dataSize) == List(300 * K, 300 * K, 50 * K))

    val in: SeekableByteChannel = open(bytes.toByteArray)
    assert(in.size == data.length)
    assert(in.position(500 * K) eq in)
    for (buffer <- List(ByteBuffer.allocateDirect(150 * K), ByteBuffer.allocate(150 * K))) {
      in.position(500 * K)
      while (in.read(buffer) > 0) {}
      assert(!buffer.hasRemaining && in.position == data.length)
      (buffer: Buffer).flip()
      val got = new Array[Byte](150 * K)
      buffer.get(got)
      same(got, Arrays.copyOfRange(data, 500 * K, 650 * K))
    }
    assert(in.read(ByteBuffer.allocate(1)) == -1)
    assertThrows[NonWritableChannelException](in.write(ByteBuffer.allocate(1)))
    assertThrows[NonWritableChannelException](in.truncate(0))
    in.close()
    assert(!in.isOpen)
    assertThrows[ClosedChannelException](in.read(ByteBuffer.allocate(1)))
    assertThrows[ClosedChannelException](in.position)
  }

  it should "nest, as a stream reads from any seekable channel" in {
    val data  = json(300 * K)
    val inner = compress(data, 100 * K)
    val outer = compress(inner, 5 * K)
    Using.resource(new ZstdSeekableInputStream(open(outer))) { in =>
      same(readAt(in, 250 * K, 100), Arrays.copyOfRange(data, 250 * K, 250 * K + 100))
    }
  }

  // ---------------------------------------------------------------- reading

  "A read" should "take only the frame it needs from the source" in {
    val data   = json(900 * K)
    val file   = compress(data, FrameSize, level = 1)
    val frames = parse(file)
    val source = new MemorySource(file)
    Using.resource(new ZstdSeekableInputStream(source)) { in =>
      source.bytesRead = 0
      same(readAt(in, 600 * K, 100), Arrays.copyOfRange(data, 600 * K, 600 * K + 100))
      assert(source.bytesRead <= frames.last.compressed.length)
      assert(in.getFrameAt(600 * K - 1) == 1)
      assert(in.getFrameAt(600 * K) == 2)
    }
    assert(source.closed)
  }

  it should "work with a source that gives a few bytes at a time" in {
    val data = json(650 * K)
    val file = compress(data, FrameSize)
    Using.resource(new ZstdSeekableInputStream(new MemorySource(file, maxRead = 7)))(in => same(readAll(in), data))
  }

  "position, skip and available" should "follow the reads" in {
    val data = json(400 * K)
    Using.resource(open(compress(data, FrameSize))) { in =>
      assert(in.read() == '[')
      assert(in.position == 1)
      assert(in.available > 0)
      assert(in.skip(310 * K) == 310 * K)
      assert(in.position == 310 * K + 1)
      assert(in.read() == data(310 * K + 1))
      assert(in.skip(Long.MaxValue) == 90 * K - 2)
      assert(in.read() == -1)
      in.seek(data.length)
      assert(in.read(new Array[Byte](10)) == -1)
      assertThrows[IllegalArgumentException](in.seek(-1))
      in.seek(data.length + 1000)
      assert(in.position == data.length + 1000)
      assert(in.available == 0 && in.skip(5) == 0)
      assert(in.read() == -1)
      in.seek(0)
      assert(in.read() == '[')
    }
  }

  "A failing source" should "give its own exception, and the stream should work afterwards" in {
    val data = json(900 * K)
    val file = compress(data, FrameSize)
    var fail = false
    val source = new MemorySource(file) {
      override def read(dst: ByteBuffer): Int =
        if (fail) throw new IOException("network down") else super.read(dst)
    }
    Using.resource(new ZstdSeekableInputStream(source)) { in =>
      readAt(in, 0, 10)
      fail = true
      assert(intercept[IOException](readAt(in, 700 * K, 10)).getMessage == "network down")
      fail = false
      same(readAt(in, 700 * K, 10), Arrays.copyOfRange(data, 700 * K, 700 * K + 10))
    }
  }

  "A file without data" should "have an empty seek table" in {
    val file = compress(Array.emptyByteArray)
    assert(file.length == 17)
    assert(parse(file).isEmpty)
    Using.resource(open(file)) { in =>
      assert(in.size == 0 && in.getFrameCount == 0)
      assert(in.read() == -1)
    }
  }

  "The checksums" should "reveal changed data" in {
    // Random data is stored as it is, so that zstd itself cannot notice a changed byte.
    val data = new Array[Byte](100 * K)
    new Random(3).nextBytes(data)
    val file = compress(data, 40 * K, checksum = true)
    assert(parse(file).forall(_.checksum.isDefined))
    Using.resource(open(file))(in => same(readAll(in), data))
    file(1000) = (file(1000) + 1).toByte
    Using.resource(open(file))(in => assertThrows[ZstdIOException](readAll(in)))
  }

  // ---------------------------------------------------------------- crashes

  "A file without a seek table" should "be refused with a clear message" in {
    val file = compress(json(400 * K), FrameSize)
    for (size <- List(0, 5, 100, file.length - 1)) {
      val e = intercept[ZstdIOException](open(Arrays.copyOf(file, size)))
      assert(e.getErrorCode == Zstd.errPrefixUnknown())
      assert(e.getMessage.contains("seek table"))
    }
  }

  private def repair(damaged: Array[Byte], checksum: Boolean = false): (Long, Array[Byte]) = {
    val bytes = new ByteArrayOutputStream
    val size = Using.resource(new ZstdSeekableOutputStream(bytes, 3, 0, 0, checksum, false)) { out =>
      ZstdSeekableOutputStream.repair(new MemorySource(damaged), out)
    }
    (size, bytes.toByteArray)
  }

  "repair" should "recover everything up to the last flush, wherever the crash cut the file" in {
    val data    = json(700 * K)
    val bytes   = new ByteArrayOutputStream
    var flushed = List((0, 0)) // file size, data size
    val out     = new ZstdSeekableOutputStream(bytes, 3, FrameSize)
    for (from <- data.indices by 20 * K) {
      out.write(data, from, 20 * K)
      out.flush()
      flushed ::= ((bytes.size, from + 20 * K))
    }
    val crashed = bytes.toByteArray
    out.close()
    val original = parse(bytes.toByteArray)
    val random   = new Random(4)
    for (cut <- crashed.length :: 0 :: 3 :: List.fill(40)(random.nextInt(crashed.length))) {
      val (size, repaired) = repair(Arrays.copyOf(crashed, cut), checksum = true)
      val atLeast          = flushed.collectFirst { case (file, n) if file <= cut => n }.get
      assert(size >= atLeast && size <= atLeast + 20 * K)
      val frames = parse(repaired)
      assert(frames.map(_.dataSize.toLong).sum == size)
      // Complete frames are copied, not compressed again.
      frames.zip(original).dropRight(1).foreach { case (now, before) => same(now.compressed, before.compressed) }
      Using.resource(open(repaired))(in => same(readAll(in), Arrays.copyOf(data, size.toInt)))
    }
  }

  it should "recover what is before a corrupted block" in {
    val data  = json(200 * K)
    val bytes = new ByteArrayOutputStream
    val out   = new ZstdSeekableOutputStream(bytes)
    out.write(data, 0, 60 * K)
    out.flush()
    val good = bytes.size
    out.write(data, 60 * K, 140 * K)
    out.close()
    val file = bytes.toByteArray
    file(good) = 7 // a block of the reserved type, which is always an error
    val (size, repaired) = repair(file)
    assert(size == 60 * K)
    Using.resource(open(repaired))(in => same(readAll(in), Arrays.copyOf(data, 60 * K)))
  }

  it should "leave a complete file as it is, and refuse what is not zstd" in {
    val file = compress(json(650 * K), FrameSize)
    val (size, repaired) = repair(file)
    assert(size == 650 * K)
    same(repaired, file)
    assertThrows[ZstdIOException](repair("this is not zstd data".getBytes(UTF_8)))
  }

  it should "work from file to file" in withFile { damaged =>
    withFile { fixed =>
      val data = json(500 * K)
      val file = compress(data, FrameSize)
      Files.write(damaged, Arrays.copyOf(file, file.length - 10))
      Using.resources(FileChannel.open(damaged), new ZstdSeekableOutputStream(openForWrite(fixed))) { (from, to) =>
        assert(ZstdSeekableOutputStream.repair(from, to) == data.length)
      }
      Using.resource(new ZstdSeekableInputStream(FileChannel.open(fixed)))(in => same(readAll(in), data))
    }
  }

  "A failed write" should "stop the stream, and leave the output as a crash does" in {
    val data  = json(650 * K)
    val bytes = new ByteArrayOutputStream
    var full  = false
    var closed = false
    val out = new ZstdSeekableOutputStream(new OutputStream {
      def write(b: Int): Unit = throw new UnsupportedOperationException
      override def write(b: Array[Byte], offset: Int, length: Int): Unit =
        if (full) throw new IOException("disk full") else bytes.write(b, offset, length)
      override def close(): Unit = closed = true
    }, 3, FrameSize)
    out.write(data, 0, 400 * K)
    out.flush()
    full = true
    assert(intercept[IOException](out.write(data, 400 * K, 250 * K)).getMessage == "disk full")
    full = false
    assertThrows[IOException](out.write(1))
    assertThrows[IOException](out.flush())
    out.close()
    assert(closed)
    same(decompressAll(bytes.toByteArray, continuous = true), Arrays.copyOf(data, 400 * K))
  }

  "Closed streams" should "refuse to work, and close again quietly" in {
    val bytes = new ByteArrayOutputStream
    val out   = new ZstdSeekableOutputStream(bytes)
    out.close()
    val size = bytes.size
    out.close()
    assert(bytes.size == size)
    assertThrows[IOException](out.write(1))
    val in = open(bytes.toByteArray)
    in.close()
    in.close()
    assertThrows[IOException](in.read())
    assertThrows[IOException](in.getFrameSize(0))
  }
}

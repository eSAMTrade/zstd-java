import com.esamtrade.zstd.Zstd;
import com.esamtrade.zstd.ZstdInputStream;
import com.esamtrade.zstd.ZstdOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

/** Loads the native library from the jar and round-trips data: for architectures too slow for the suite. */
public class Smoke {
    public static void main(String[] args) throws IOException {
        byte[] data = new byte[1 << 20];
        Random random = new Random(1);
        for (int i = 0; i < data.length; i++) data[i] = (byte) random.nextInt(16);

        byte[] compressed = Zstd.compress(data, 3);
        check(Arrays.equals(data, Zstd.decompress(compressed, data.length)), "one shot");

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (ZstdOutputStream out = new ZstdOutputStream(sink)) {
            out.write(data);
        }
        ByteArrayOutputStream restored = new ByteArrayOutputStream();
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
            byte[] buffer = new byte[8192];
            for (int n = in.read(buffer); n != -1; n = in.read(buffer)) restored.write(buffer, 0, n);
        }
        check(Arrays.equals(data, restored.toByteArray()), "streams");
        System.out.println("OK on " + System.getProperty("os.arch") + ", Java " + System.getProperty("java.version"));
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what + " round trip failed");
    }
}

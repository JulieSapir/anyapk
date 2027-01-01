package local.anyapk;

import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class BundleToc {
    private static final BundleToc EMPTY = new BundleToc(ByteBuffer.allocate(0));
    private static final String[] ABIS = {"", "armeabi", "armeabi-v7a", "arm64-v8a", "x86",
            "x86_64", "mips", "mips64", "riscv64"};
    private static final int[] DENSITIES = {0, 0, 120, 160, 213, 240, 320, 480, 640};
    private final ByteBuffer data;

    private BundleToc(ByteBuffer data) {
        this.data = data;
    }

    static List<String> select(byte[] bytes, Resources resources) throws IOException {
        BundleToc toc = new BundleToc(ByteBuffer.wrap(bytes));
        int dpi = resources.getDisplayMetrics().densityDpi;
        LocaleList locales = resources.getConfiguration().getLocales();
        List<String> selected = new ArrayList<>();
        int best = -1;
        for (BundleToc variant : toc.fields(1)) {
            BundleToc target = variant.first(1);
            int priority = variant.number(3);
            if (priority <= best || !target.first(1).sdkMatches() || !target.first(2).abiMatches()
                    || !target.first(3).densityMatches(dpi)) continue;
            List<String> paths = new ArrayList<>();
            for (BundleToc set : variant.fields(2)) {
                if (!set.first(1).first(5).first(1).sdkMatches()) continue;
                set.addApks(paths, dpi, locales);
            }
            if (!paths.isEmpty()) {
                selected = paths;
                best = priority;
            }
        }
        if (selected.isEmpty()) throw new IOException("APKS 中没有适合当前设备的安装包");
        for (BundleToc assets : toc.fields(3)) assets.addApks(selected, dpi, locales);
        return selected;
    }

    private void addApks(List<String> paths, int dpi, LocaleList locales) throws IOException {
        boolean needsAbi = false;
        boolean foundAbi = false;
        for (BundleToc apk : fields(2)) {
            if (apk.fields(3).isEmpty() && apk.fields(4).isEmpty() && apk.fields(7).isEmpty()) continue;
            BundleToc target = apk.first(1);
            BundleToc abi = target.first(1);
            needsAbi |= abi.data.hasRemaining();
            if (abi.abiMatches() && target.first(3).languageMatches(locales)
                    && target.first(4).densityMatches(dpi) && target.first(5).sdkMatches()) {
                paths.add(apk.first(2).text());
                foundAbi |= abi.data.hasRemaining();
            }
        }
        if (needsAbi && !foundAbi) throw new IOException("APKS 中没有适合当前设备架构的分包");
    }

    private boolean sdkMatches() throws IOException {
        if (!data.hasRemaining()) return true;
        int min = first(1).first(1).number(1);
        if (min > Build.VERSION.SDK_INT) return false;
        for (BundleToc alternative : fields(2)) {
            int other = alternative.first(1).number(1);
            if (other > min && other <= Build.VERSION.SDK_INT) return false;
        }
        return true;
    }

    private boolean abiMatches() throws IOException {
        if (!data.hasRemaining()) return true;
        List<String> names = Arrays.asList(ABIS);
        List<BundleToc> values = fields(1);
        List<BundleToc> alternatives = fields(2);
        for (String supported : Build.SUPPORTED_ABIS) {
            int id = names.indexOf(supported);
            for (BundleToc value : values) if (value.number(1) == id) return true;
            for (BundleToc other : alternatives) if (other.number(1) == id) return false;
        }
        return values.isEmpty();
    }

    private boolean densityMatches(int dpi) throws IOException {
        if (!data.hasRemaining()) return true;
        int value = first(1).density();
        for (BundleToc alternative : fields(2)) {
            int other = alternative.density();
            int low = Math.min(value, other);
            int high = Math.max(value, other);
            boolean preferLow = dpi <= low || (dpi < high && (2L * low - dpi) * high > (long) dpi * dpi);
            if (value != (preferLow ? low : high)) return false;
        }
        return true;
    }

    private int density() throws IOException {
        int alias = number(1);
        if (alias < 0 || alias >= DENSITIES.length) throw new IOException("APKS 屏幕密度无效");
        return alias == 0 ? number(2) : DENSITIES[alias];
    }

    private boolean languageMatches(LocaleList locales) throws IOException {
        List<BundleToc> languages = fields(1);
        for (BundleToc language : languages) {
            String code = language.text();
            for (int i = 0; i < locales.size(); i++) {
                if (locales.get(i).getLanguage().equals(code)) return true;
            }
        }
        return languages.isEmpty();
    }

    private String text() {
        return StandardCharsets.UTF_8.decode(data.duplicate()).toString();
    }

    private int number(int field) throws IOException {
        ByteBuffer value = first(field).data.duplicate();
        return value.hasRemaining() ? varint(value) : 0;
    }

    private BundleToc first(int field) throws IOException {
        if (!data.hasRemaining()) return EMPTY;
        List<BundleToc> values = fields(field);
        return values.isEmpty() ? EMPTY : values.get(0);
    }

    private List<BundleToc> fields(int field) throws IOException {
        List<BundleToc> values = new ArrayList<>();
        ByteBuffer in = data.duplicate();
        while (in.hasRemaining()) {
            int key = varint(in);
            int start = in.position();
            switch (key & 7) {
                case 0: varint(in); break;
                case 1:
                case 5:
                    int size = (key & 7) == 1 ? 8 : 4;
                    if (size > in.remaining()) throw new IOException("APKS 索引损坏");
                    in.position(start + size);
                    break;
                case 2:
                    int length = varint(in);
                    start = in.position();
                    if (length < 0 || length > in.remaining()) throw new IOException("APKS 索引损坏");
                    in.position(start + length);
                    break;
                default: throw new IOException("APKS 索引损坏");
            }
            if ((key >>> 3) == field) {
                if (values.size() >= 8192) throw new IOException("APKS 索引过大");
                ByteBuffer value = data.duplicate();
                value.position(start);
                value.limit(in.position());
                values.add(new BundleToc(value.slice()));
            }
        }
        return values;
    }

    private static int varint(ByteBuffer in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 64 && in.hasRemaining(); shift += 7) {
            int b = in.get() & 255;
            if (shift < 32) value |= (b & 127) << shift;
            if (b < 128) return value;
        }
        throw new IOException("APKS 索引损坏");
    }
}

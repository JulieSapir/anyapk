package local.anyapk;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class AssetStore {
    private AssetStore() {}

    static File install(Context context) throws IOException {
        File target = new File(context.getFilesDir(), "store");
        delete(target);
        copy(context.getAssets(), "store", target);
        return target;
    }

    private static void copy(AssetManager assets, String path, File target) throws IOException {
        String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            target.getParentFile().mkdirs();
            try (InputStream in = assets.open(path)) {
                Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return;
        }
        target.mkdirs();
        for (String child : children) {
            copy(assets, path + "/" + child, new File(target, child));
        }
    }

    private static void delete(File file) {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) delete(child);
        }
        file.delete();
    }
}

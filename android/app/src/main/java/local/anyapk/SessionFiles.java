package local.anyapk;

import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

final class SessionFiles implements AutoCloseable {
    private static boolean cleaned;
    private final Map<File, ParcelFileDescriptor> handles = new HashMap<>();
    private long memoryLeft = 8L << 20;
    final File dir;

    static synchronized void cleanAbandonedSessions(Context context) {
        if (cleaned) return;
        File[] old = context.getCacheDir().listFiles(f -> f.getName().startsWith("anyapk-session-"));
        if (old != null) for (File file : old) delete(file);
        cleaned = true;
    }

    SessionFiles(Context context) throws IOException {
        cleanAbandonedSessions(context);
        dir = Files.createTempDirectory(context.getCacheDir().toPath(), "anyapk-session-").toFile();
    }

    static boolean link(File file, ParcelFileDescriptor fd) {
        try {
            Files.createSymbolicLink(file.toPath(), new File("/proc/self/fd/" + fd.getFd()).toPath());
            try (FileInputStream ignored = new FileInputStream(file)) {
                return true;
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            file.delete();
            return false;
        }
    }

    OutputStream memory(File file, long size) {
        if (Build.VERSION.SDK_INT < 30 || size <= 0 || size > memoryLeft) return null;
        try {
            FileDescriptor memory = Os.memfd_create("anyapk", OsConstants.MFD_CLOEXEC);
            ParcelFileDescriptor fd;
            try {
                fd = ParcelFileDescriptor.dup(memory);
                handles.put(file, fd);
            } finally {
                Os.close(memory);
            }
            if (link(file, fd)) {
                OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd.dup());
                memoryLeft -= size;
                return out;
            }
        } catch (ErrnoException | IOException | SecurityException ignored) {}
        release(file);
        return null;
    }

    OutputStream output(File file, long size) throws IOException {
        OutputStream out = memory(file, size);
        return out != null ? out : Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW);
    }

    boolean makeRegular(File path) throws IOException {
        if (path.isDirectory()) {
            boolean changed = false;
            File[] parts = path.listFiles();
            if (parts != null) for (File part : parts) changed |= makeRegular(part);
            return changed;
        }
        if (!Files.isSymbolicLink(path.toPath())) return false;
        try (FileInputStream in = new FileInputStream(path)) {
            release(path);
            Files.copy(in, path.toPath());
        }
        return true;
    }

    void release(File file) {
        if (!file.toPath().normalize().startsWith(dir.toPath())) return;
        ParcelFileDescriptor fd = handles.remove(file);
        if (fd != null) {
            try { fd.close(); } catch (IOException ignored) {}
        }
        file.delete();
    }

    @Override public void close() {
        for (ParcelFileDescriptor fd : handles.values()) {
            try { fd.close(); } catch (IOException ignored) {}
        }
        handles.clear();
        delete(dir);
    }

    private static void delete(File file) {
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        file.delete();
    }
}

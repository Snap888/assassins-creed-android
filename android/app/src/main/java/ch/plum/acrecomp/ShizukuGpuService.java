package ch.plum.acrecomp;

import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.Locale;

/**
 * Runs inside Shizuku's shell/root user-service process.
 * Reads only public kernel telemetry nodes; it never changes device state.
 */
public final class ShizukuGpuService extends IShizukuGpuService.Stub {
    private static final String[] STATIC_PATHS = {
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/busy_percent",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
            "/sys/devices/platform/kgsl-3d0.0/gpu_busy_percentage",
            "/sys/class/devfreq/gpu/load",
            "/sys/class/drm/card0/device/gpu_busy_percent",
            "/sys/kernel/gpu/gpu_busy",
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading"
    };
    private static final String[] VALUE_NAMES = {
            "gpu_busy_percentage", "busy_percent", "gpu_busy_percent",
            "gpu_load", "utilisation", "utilization", "load", "gpu_busy", "gpubusy"
    };
    private String selectedPath;
    private long lastProbeMs;

    @Override public synchronized int readGpuUtilization() throws RemoteException {
        long now = android.os.SystemClock.elapsedRealtime();
        if (selectedPath == null || now - lastProbeMs >= 5000) probe(now);
        if (selectedPath == null) return -1;
        String raw = read(selectedPath);
        int value = parse(selectedPath, raw);
        if (value < 0) {
            selectedPath = null;
            lastProbeMs = 0;
        }
        return value;
    }

    private void probe(long now) {
        lastProbeMs = now;
        selectedPath = null;
        for (String path : STATIC_PATHS) {
            if (parse(path, read(path)) >= 0) { selectedPath = path; return; }
        }
        String[] roots = {
                "/sys/class/kgsl", "/sys/class/devfreq",
                "/sys/devices/virtual/devfreq", "/sys/class/misc",
                "/sys/devices/platform"
        };
        for (String root : roots) {
            File[] nodes = new File(root).listFiles();
            if (nodes == null) continue;
            for (File node : nodes) {
                String name = node.getName().toLowerCase(Locale.ROOT);
                if (!isGpuName(name) && !root.endsWith("/kgsl")) continue;
                if (probeDirectory(node)) return;
                if (probeDirectory(new File(node, "device"))) return;
                if (name.equals("soc")) {
                    File[] devices = node.listFiles();
                    if (devices == null) continue;
                    for (File device : devices) {
                        if (isGpuName(device.getName().toLowerCase(Locale.ROOT))
                                && (probeDirectory(device) || probeDirectory(new File(device, "device")))) return;
                    }
                }
            }
        }
    }

    private boolean probeDirectory(File dir) {
        for (String name : VALUE_NAMES) {
            File candidate = new File(dir, name);
            if (parse(candidate.getAbsolutePath(), read(candidate.getAbsolutePath())) >= 0) {
                selectedPath = candidate.getAbsolutePath();
                return true;
            }
        }
        return false;
    }

    private static boolean isGpuName(String name) {
        return name.contains("gpu") || name.contains("kgsl") || name.contains("mali")
                || name.contains("adreno") || name.contains("g3d") || name.contains("pvr")
                || name.contains("powervr") || name.contains("rogue") || name.contains("sgpu")
                || name.contains("xclipse");
    }

    private static String read(String path) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(path)))) {
            String line = reader.readLine();
            return line == null ? "" : line.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static int parse(String path, String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        if (path.endsWith("/gpubusy")) {
            String[] parts = raw.split("\\s+");
            if (parts.length < 2) return -1;
            try {
                long busy = Long.parseLong(parts[0]);
                long total = Long.parseLong(parts[1]);
                if (busy < 0 || total <= 0) return -1;
                // KGSL reports its last completed busy/total window, not lifetime counters.
                return clamp(100.0 * busy / total);
            } catch (NumberFormatException ignored) { return -1; }
        }
        String value = raw.toLowerCase(Locale.ROOT);
        int marker = value.indexOf("util");
        if (marker >= 0) value = value.substring(marker);
        int start = -1;
        for (int i = 0; i < value.length(); i++) {
            if (Character.isDigit(value.charAt(i)) || value.charAt(i) == '-') { start = i; break; }
        }
        if (start < 0) return -1;
        int end = start + 1;
        while (end < value.length() && (Character.isDigit(value.charAt(end)) || value.charAt(end) == '.')) end++;
        try {
            double percent = Double.parseDouble(value.substring(start, end));
            if (percent < 0 || percent > 100) return -1;
            return clamp(percent);
        } catch (NumberFormatException ignored) { return -1; }
    }

    private static int clamp(double value) {
        return (int) Math.max(0, Math.min(100, Math.round(value)));
    }

    @Override public void destroy() {
        System.exit(0);
    }
}

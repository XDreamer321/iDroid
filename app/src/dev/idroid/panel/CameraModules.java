// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java inventory formatting, rear camera module discovery, and selection logic with
 * safe fallback and legacy preference migration.
 */
final class CameraModules {
    static final String KEY_AUTO = "auto";
    static final String KEY_LEGACY_ULTRAWIDE = "ultrawide";
    static final String PREFIX_ZOOM = "zoom:";
    static final String PREFIX_ID = "id:";
    static final float ULTRA_WIDE_THRESHOLD = 0.95f;
    private static final float FULL_FRAME_DIAGONAL_MM = 43.266615f;

    private CameraModules() {}

    static final class PhysicalCameraInfo {
        final String id;
        final float[] focalLengths;
        final float sensorWidthMm;
        final float sensorHeightMm;

        PhysicalCameraInfo(String id, float[] focalLengths, float sensorWidthMm, float sensorHeightMm) {
            this.id = id;
            this.focalLengths = focalLengths == null ? new float[0] : focalLengths.clone();
            this.sensorWidthMm = sensorWidthMm;
            this.sensorHeightMm = sensorHeightMm;
        }

        float primaryFocalLength() {
            return focalLengths.length > 0 ? focalLengths[0] : 0f;
        }

        float equiv35mmFocalLength() {
            return computeEquiv35mm(primaryFocalLength(), sensorWidthMm, sensorHeightMm);
        }
    }

    static final class BackCameraInfo {
        final String id;
        final boolean usable;
        final boolean logicalMultiCamera;
        final List<String> physicalIds;
        final List<PhysicalCameraInfo> physicalInfos;
        final float[] focalLengths;
        final float sensorWidthMm;
        final float sensorHeightMm;
        final boolean hasZoomRatioRange;
        final float minZoomRatio;
        final float maxZoomRatio;
        final float maxDigitalZoom;

        BackCameraInfo(
                String id,
                boolean usable,
                boolean logicalMultiCamera,
                List<String> physicalIds,
                List<PhysicalCameraInfo> physicalInfos,
                float[] focalLengths,
                float sensorWidthMm,
                float sensorHeightMm,
                boolean hasZoomRatioRange,
                float minZoomRatio,
                float maxZoomRatio,
                float maxDigitalZoom) {
            this.id = id;
            this.usable = usable;
            this.logicalMultiCamera = logicalMultiCamera;
            List<String> sortedIds = physicalIds == null ? new ArrayList<>() : new ArrayList<>(physicalIds);
            Collections.sort(sortedIds);
            this.physicalIds = Collections.unmodifiableList(sortedIds);
            this.physicalInfos = physicalInfos == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(physicalInfos));
            this.focalLengths = focalLengths == null ? new float[0] : focalLengths.clone();
            this.sensorWidthMm = sensorWidthMm;
            this.sensorHeightMm = sensorHeightMm;
            this.hasZoomRatioRange = hasZoomRatioRange;
            this.minZoomRatio = minZoomRatio;
            this.maxZoomRatio = maxZoomRatio;
            this.maxDigitalZoom = maxDigitalZoom;
        }

        float primaryFocalLength() {
            return focalLengths.length > 0 ? focalLengths[0] : 0f;
        }

        float equiv35mmFocalLength() {
            return computeEquiv35mm(primaryFocalLength(), sensorWidthMm, sensorHeightMm);
        }

        boolean hasUltraWideZoom() {
            return hasZoomRatioRange && minZoomRatio > 0f && minZoomRatio < ULTRA_WIDE_THRESHOLD;
        }
    }

    enum ModuleKind {
        AUTO,
        ULTRA_WIDE,
        TELEPHOTO,
        STANDALONE
    }

    static final class RearModule {
        final String key;
        final ModuleKind kind;
        final String cameraId;
        final Float zoomRatio;
        final float focalLengthMm;
        final float approxZoom;
        final boolean viaZoomRatio;
        final int equiv35mm;

        RearModule(
                String key,
                ModuleKind kind,
                String cameraId,
                Float zoomRatio,
                float focalLengthMm,
                float approxZoom,
                boolean viaZoomRatio) {
            this(key, kind, cameraId, zoomRatio, focalLengthMm, approxZoom, viaZoomRatio, 0);
        }

        RearModule(
                String key,
                ModuleKind kind,
                String cameraId,
                Float zoomRatio,
                float focalLengthMm,
                float approxZoom,
                boolean viaZoomRatio,
                int equiv35mm) {
            this.key = key;
            this.kind = kind;
            this.cameraId = cameraId;
            this.zoomRatio = zoomRatio;
            this.focalLengthMm = focalLengthMm;
            this.approxZoom = approxZoom;
            this.viaZoomRatio = viaZoomRatio;
            this.equiv35mm = equiv35mm;
        }
    }

    static final class Selection {
        final String cameraId;
        final Float zoomRatio;
        final boolean fallback;
        final String reason;
        final boolean isPrimaryDefault;

        Selection(String cameraId, Float zoomRatio, boolean fallback, String reason, boolean isPrimaryDefault) {
            this.cameraId = cameraId;
            this.zoomRatio = zoomRatio;
            this.fallback = fallback;
            this.reason = reason;
            this.isPrimaryDefault = isPrimaryDefault;
        }
    }

    private static float computeEquiv35mm(float focalMm, float sensorW, float sensorH) {
        if (focalMm <= 0f || sensorW <= 0f || sensorH <= 0f) return 0f;
        double diag = Math.hypot(sensorW, sensorH);
        if (diag <= 0.0) return 0f;
        return (float) (focalMm * (FULL_FRAME_DIAGONAL_MM / diag));
    }

    static String formatFloat(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return String.valueOf(v);
        if (Math.abs(v) < 0.005f) v = 0f;
        String s = String.format(Locale.ROOT, "%.2f", v);
        int dot = s.indexOf('.');
        if (dot >= 0) {
            int end = s.length();
            while (end > dot + 1 && s.charAt(end - 1) == '0') end--;
            if (end == dot + 1) end = dot;
            s = s.substring(0, end);
        }
        return s;
    }

    static String zoomKey(float ratio) {
        return PREFIX_ZOOM + formatFloat(ratio);
    }

    private static String formatFocalArray(float[] focals) {
        if (focals == null || focals.length == 0) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < focals.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(formatFloat(focals[i])).append("mm");
        }
        return sb.append(']').toString();
    }

    private static String formatSensorSize(float w, float h) {
        if (w <= 0f || h <= 0f) return "n/a";
        return String.format(Locale.ROOT, "%sx%smm", formatFloat(w), formatFloat(h));
    }

    static List<String> formatInventoryLogs(List<String> allCameraIds, List<BackCameraInfo> backCameras) {
        List<String> lines = new ArrayList<>();
        lines.add("Camera2 inventory: allIds=" + (allCameraIds == null ? "[]" : allCameraIds.toString()));
        if (backCameras == null) return lines;
        for (BackCameraInfo b : backCameras) {
            StringBuilder sb = new StringBuilder();
            sb.append("Camera2 back id=").append(b.id)
                    .append(" usable=").append(b.usable)
                    .append(" logical=").append(b.logicalMultiCamera)
                    .append(" physicalIds=").append(b.physicalIds)
                    .append(" focalLengths=").append(formatFocalArray(b.focalLengths))
                    .append(" sensorSize=").append(formatSensorSize(b.sensorWidthMm, b.sensorHeightMm))
                    .append(" zoomRatioRange=");
            if (b.hasZoomRatioRange) {
                sb.append('[').append(formatFloat(b.minZoomRatio)).append(", ")
                        .append(formatFloat(b.maxZoomRatio)).append(']');
            } else {
                sb.append("n/a");
            }
            sb.append(" maxDigitalZoom=").append(b.maxDigitalZoom > 0f ? formatFloat(b.maxDigitalZoom) : "n/a");
            if (!b.physicalInfos.isEmpty()) {
                sb.append(" physicalDetails=[");
                for (int i = 0; i < b.physicalInfos.size(); i++) {
                    PhysicalCameraInfo p = b.physicalInfos.get(i);
                    if (i > 0) sb.append(", ");
                    sb.append(p.id)
                            .append(":focal=").append(formatFocalArray(p.focalLengths))
                            .append(" sensor=").append(formatSensorSize(p.sensorWidthMm, p.sensorHeightMm));
                }
                sb.append(']');
            }
            lines.add(sb.toString());
        }
        return lines;
    }

    static BackCameraInfo primaryBack(List<BackCameraInfo> backCameras) {
        if (backCameras == null) return null;
        for (BackCameraInfo b : backCameras) {
            if (b.usable) return b;
        }
        return null;
    }

    private static PhysicalCameraInfo resolveMainPhysical(BackCameraInfo primary) {
        List<PhysicalCameraInfo> valid = new ArrayList<>();
        for (PhysicalCameraInfo p : primary.physicalInfos) {
            if (p.primaryFocalLength() > 0f) valid.add(p);
        }
        if (valid.size() < 2) return null;
        boolean useEquiv = true;
        for (PhysicalCameraInfo p : valid) {
            if (p.equiv35mmFocalLength() <= 0f) {
                useEquiv = false;
                break;
            }
        }
        float widestVal = Float.MAX_VALUE;
        for (PhysicalCameraInfo p : valid) {
            float m = useEquiv ? p.equiv35mmFocalLength() : p.primaryFocalLength();
            if (m < widestVal) widestVal = m;
        }
        float targetMain = primary.hasUltraWideZoom() ? (widestVal / primary.minZoomRatio) : widestVal;
        PhysicalCameraInfo best = null;
        float bestDiff = Float.MAX_VALUE;
        for (PhysicalCameraInfo p : valid) {
            float m = useEquiv ? p.equiv35mmFocalLength() : p.primaryFocalLength();
            float diff = Math.abs(m - targetMain);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = p;
            }
        }
        return best;
    }

    private static float relativeFocalRatio(BackCameraInfo primary, BackCameraInfo other) {
        PhysicalCameraInfo mainPhysical = resolveMainPhysical(primary);
        if (mainPhysical != null) {
            float mEquiv = mainPhysical.equiv35mmFocalLength();
            float oEquiv = other.equiv35mmFocalLength();
            if (mEquiv > 0f && oEquiv > 0f) return oEquiv / mEquiv;
            float mFocal = mainPhysical.primaryFocalLength();
            float oFocal = other.primaryFocalLength();
            if (mFocal > 0f && oFocal > 0f) return oFocal / mFocal;
        }
        float pEquiv = primary.equiv35mmFocalLength();
        float oEquiv = other.equiv35mmFocalLength();
        if (pEquiv > 0f && oEquiv > 0f) return oEquiv / pEquiv;
        float pFocal = primary.primaryFocalLength();
        float oFocal = other.primaryFocalLength();
        if (pFocal > 0f && oFocal > 0f) return oFocal / pFocal;
        return 0f;
    }

    private static float physicalRelativeRatio(
            BackCameraInfo primary, PhysicalCameraInfo p, PhysicalCameraInfo mainPhysical) {
        if (mainPhysical != null) {
            float mEquiv = mainPhysical.equiv35mmFocalLength();
            float oEquiv = p.equiv35mmFocalLength();
            if (mEquiv > 0f && oEquiv > 0f) return oEquiv / mEquiv;
            float mFocal = mainPhysical.primaryFocalLength();
            float oFocal = p.primaryFocalLength();
            if (mFocal > 0f && oFocal > 0f) return oFocal / mFocal;
        }
        float pEquiv = primary.equiv35mmFocalLength();
        float oEquiv = p.equiv35mmFocalLength();
        if (pEquiv > 0f && oEquiv > 0f) return oEquiv / pEquiv;
        float pFocal = primary.primaryFocalLength();
        float oFocal = p.primaryFocalLength();
        if (pFocal > 0f && oFocal > 0f) return oFocal / pFocal;
        return 0f;
    }

    static BackCameraInfo standaloneUltraWide(List<BackCameraInfo> backCameras) {
        BackCameraInfo primary = primaryBack(backCameras);
        if (primary == null) return null;
        BackCameraInfo best = null;
        float bestRatio = 0.85f;
        for (BackCameraInfo cand : backCameras) {
            if (!cand.usable || cand.id.equals(primary.id)) continue;
            float ratio = relativeFocalRatio(primary, cand);
            if (ratio > 0f && ratio < bestRatio) {
                bestRatio = ratio;
                best = cand;
            }
        }
        return best;
    }

    private static float clampZoom(BackCameraInfo primary, float z) {
        return Math.max(primary.minZoomRatio, Math.min(primary.maxZoomRatio, z));
    }

    private static boolean containsCloseZoom(List<Float> ratios, float candidate) {
        for (Float existing : ratios) {
            if (Math.abs(existing - candidate) < 0.15f) return true;
        }
        return false;
    }

    static List<RearModule> discoverRearModules(List<BackCameraInfo> backCameras) {
        BackCameraInfo primary = primaryBack(backCameras);
        if (primary == null) return Collections.emptyList();

        PhysicalCameraInfo primaryMain = resolveMainPhysical(primary);
        int mainEquiv = primaryMain != null
                ? Math.round(primaryMain.equiv35mmFocalLength())
                : Math.round(primary.equiv35mmFocalLength());

        List<RearModule> modules = new ArrayList<>();
        modules.add(new RearModule(
                KEY_AUTO,
                ModuleKind.AUTO,
                primary.id,
                null,
                primary.primaryFocalLength(),
                1.0f,
                false,
                mainEquiv));

        List<RearModule> ultraWides = new ArrayList<>();
        List<RearModule> telephotos = new ArrayList<>();
        List<RearModule> standalones = new ArrayList<>();

        boolean hasZoomUw = false;
        boolean hasZoomTele = false;
        if (primary.hasZoomRatioRange) {
            PhysicalCameraInfo mainPhysical = primaryMain;
            if (primary.hasUltraWideZoom()) {
                float uwFocal = 0f;
                int uwEquiv = 0;
                float bestRatio = 0.90f;
                for (PhysicalCameraInfo p : primary.physicalInfos) {
                    float ratio = physicalRelativeRatio(primary, p, mainPhysical);
                    if (ratio > 0f && ratio < bestRatio) {
                        bestRatio = ratio;
                        uwFocal = p.primaryFocalLength();
                        uwEquiv = Math.round(p.equiv35mmFocalLength());
                    }
                }
                ultraWides.add(new RearModule(
                        zoomKey(primary.minZoomRatio),
                        ModuleKind.ULTRA_WIDE,
                        primary.id,
                        primary.minZoomRatio,
                        uwFocal,
                        primary.minZoomRatio,
                        true,
                        uwEquiv));
                hasZoomUw = true;
            }

            List<Float> teleRatios = new ArrayList<>();
            List<Float> teleFocals = new ArrayList<>();
            List<Integer> teleEquivs = new ArrayList<>();
            for (PhysicalCameraInfo p : primary.physicalInfos) {
                float ratio = physicalRelativeRatio(primary, p, mainPhysical);
                if (ratio <= 1.25f) continue;
                float snapped = Math.abs(ratio - Math.round(ratio)) <= 0.15f
                        ? Math.round(ratio)
                        : Math.round(ratio * 10f) / 10f;
                float clamped = clampZoom(primary, snapped);
                if (clamped >= 1.5f && !containsCloseZoom(teleRatios, clamped)) {
                    teleRatios.add(clamped);
                    teleFocals.add(p.primaryFocalLength());
                    teleEquivs.add(Math.round(p.equiv35mmFocalLength()));
                }
            }
            if (teleRatios.isEmpty() && primary.maxZoomRatio >= 2.0f) {
                for (float std : new float[] {2.0f, 3.0f, 5.0f}) {
                    if (std <= primary.maxZoomRatio + 0.01f) {
                        float clamped = clampZoom(primary, std);
                        if (!containsCloseZoom(teleRatios, clamped)) {
                            teleRatios.add(clamped);
                            teleFocals.add(0f);
                            teleEquivs.add(0);
                        }
                    }
                }
            }
            for (int i = 0; i < teleRatios.size(); i++) {
                float z = teleRatios.get(i);
                telephotos.add(new RearModule(
                        zoomKey(z),
                        ModuleKind.TELEPHOTO,
                        primary.id,
                        z,
                        teleFocals.get(i),
                        z,
                        true,
                        teleEquivs.get(i)));
            }
            hasZoomTele = !teleRatios.isEmpty();
        }

        for (BackCameraInfo cam : backCameras) {
            if (!cam.usable || cam.id.equals(primary.id)) continue;
            float ratio = relativeFocalRatio(primary, cam);
            ModuleKind kind;
            if (ratio > 0f && ratio < 0.85f) kind = ModuleKind.ULTRA_WIDE;
            else if (ratio > 1.25f) kind = ModuleKind.TELEPHOTO;
            else kind = ModuleKind.STANDALONE;
            if (primary.physicalIds.contains(cam.id)
                    && ((kind == ModuleKind.ULTRA_WIDE && hasZoomUw)
                            || (kind == ModuleKind.TELEPHOTO && hasZoomTele))) {
                continue;
            }
            RearModule mod = new RearModule(
                    PREFIX_ID + cam.id,
                    kind,
                    cam.id,
                    null,
                    cam.primaryFocalLength(),
                    ratio,
                    false,
                    Math.round(cam.equiv35mmFocalLength()));
            if (kind == ModuleKind.ULTRA_WIDE) ultraWides.add(mod);
            else if (kind == ModuleKind.TELEPHOTO) telephotos.add(mod);
            else standalones.add(mod);
        }

        Collections.sort(telephotos, new Comparator<RearModule>() {
            @Override
            public int compare(RearModule a, RearModule b) {
                return Float.compare(a.approxZoom, b.approxZoom);
            }
        });

        modules.addAll(ultraWides);
        modules.addAll(telephotos);
        modules.addAll(standalones);
        return modules;
    }

    static String effectivePreference(String rearModulePref, boolean legacyPreferWide) {
        if (rearModulePref != null && !rearModulePref.isEmpty()) return rearModulePref;
        return legacyPreferWide ? KEY_LEGACY_ULTRAWIDE : KEY_AUTO;
    }

    static Selection selectRear(List<BackCameraInfo> backCameras, boolean guestRequestedWide, String preference) {
        BackCameraInfo primary = primaryBack(backCameras);
        if (primary == null) return null;

        if (guestRequestedWide) {
            if (primary.hasUltraWideZoom()) {
                return new Selection(primary.id, primary.minZoomRatio, false, "guest-ultrawide-zoom", false);
            }
            BackCameraInfo uw = standaloneUltraWide(backCameras);
            if (uw != null) {
                return new Selection(uw.id, null, false, "guest-ultrawide-id", false);
            }
            return null;
        }

        if (preference == null || preference.isEmpty() || KEY_AUTO.equals(preference)) {
            return new Selection(primary.id, null, false, "default-main", true);
        }

        if (KEY_LEGACY_ULTRAWIDE.equals(preference)) {
            if (primary.hasUltraWideZoom()) {
                return new Selection(primary.id, primary.minZoomRatio, false, "prefer-ultrawide-zoom", false);
            }
            BackCameraInfo uw = standaloneUltraWide(backCameras);
            if (uw != null) {
                return new Selection(uw.id, null, false, "prefer-ultrawide-id", false);
            }
            return new Selection(primary.id, null, true, "fallback-no-ultrawide", true);
        }

        if (preference.startsWith(PREFIX_ZOOM)) {
            float target;
            try {
                target = Float.parseFloat(preference.substring(PREFIX_ZOOM.length()));
            } catch (NumberFormatException e) {
                return new Selection(primary.id, null, true, "fallback-invalid-zoom", true);
            }
            if (!Float.isFinite(target) || target <= 0f) {
                return new Selection(primary.id, null, true, "fallback-invalid-zoom", true);
            }
            if (primary.hasZoomRatioRange) {
                if (target < ULTRA_WIDE_THRESHOLD && !primary.hasUltraWideZoom()) {
                    BackCameraInfo uw = standaloneUltraWide(backCameras);
                    if (uw != null) {
                        return new Selection(uw.id, null, true, "fallback-zoom-to-standalone-uw", false);
                    }
                    return new Selection(primary.id, null, true, "fallback-no-ultrawide-zoom", true);
                }
                float applied = clampZoom(primary, target);
                return new Selection(primary.id, applied, Math.abs(applied - target) > 0.05f, "prefer-zoom", false);
            } else {
                if (target < ULTRA_WIDE_THRESHOLD) {
                    BackCameraInfo uw = standaloneUltraWide(backCameras);
                    if (uw != null) {
                        return new Selection(uw.id, null, true, "fallback-zoom-to-standalone-uw", false);
                    }
                }
                return new Selection(primary.id, null, true, "fallback-no-zoom-range", true);
            }
        }

        if (preference.startsWith(PREFIX_ID)) {
            String targetId = preference.substring(PREFIX_ID.length());
            for (BackCameraInfo cam : backCameras) {
                if (cam.usable && cam.id.equals(targetId)) {
                    return new Selection(cam.id, null, false, "prefer-id", cam.id.equals(primary.id));
                }
            }
            return new Selection(primary.id, null, true, "fallback-missing-id", true);
        }

        return new Selection(primary.id, null, true, "fallback-unknown-pref", true);
    }

    static int selectedIndex(List<RearModule> modules, String preference) {
        if (modules == null || modules.isEmpty()) return 0;
        if (preference != null) {
            for (int i = 0; i < modules.size(); i++) {
                if (modules.get(i).key.equals(preference)) return i;
            }
            if (KEY_LEGACY_ULTRAWIDE.equals(preference)) {
                for (int i = 0; i < modules.size(); i++) {
                    if (modules.get(i).kind == ModuleKind.ULTRA_WIDE) return i;
                }
            }
        }
        return 0;
    }

    static boolean isUltraWideSelection(List<RearModule> modules, String key) {
        if (KEY_LEGACY_ULTRAWIDE.equals(key)) return true;
        if (modules == null || key == null) return false;
        for (RearModule m : modules) {
            if (m.key.equals(key)) return m.kind == ModuleKind.ULTRA_WIDE;
        }
        return false;
    }

    static RearModule logicalTelephotoModule(List<BackCameraInfo> backCameras) {
        return logicalTelephotoModule(backCameras, KEY_AUTO);
    }

    static RearModule logicalTelephotoModule(List<BackCameraInfo> backCameras, String preference) {
        BackCameraInfo primary = primaryBack(backCameras);
        if (primary == null || !primary.hasZoomRatioRange || primary.maxZoomRatio < 2.0f) return null;
        boolean multiCam = primary.logicalMultiCamera || primary.hasUltraWideZoom() || !primary.physicalInfos.isEmpty();
        if (!multiCam) return null;
        List<RearModule> teleModules = new ArrayList<>();
        for (RearModule m : discoverRearModules(backCameras)) {
            if (m.kind == ModuleKind.TELEPHOTO && m.viaZoomRatio && m.zoomRatio != null) {
                teleModules.add(m);
            }
        }
        if (teleModules.isEmpty()) return null;
        if (preference != null && !preference.isEmpty()) {
            for (RearModule m : teleModules) {
                if (m.key.equals(preference)) return m;
            }
        }
        RearModule bestOptical = null;
        for (RearModule m : teleModules) {
            if (m.focalLengthMm > 0f && (bestOptical == null || m.zoomRatio > bestOptical.zoomRatio)) {
                bestOptical = m;
            }
        }
        return bestOptical != null ? bestOptical : teleModules.get(0);
    }

    static List<RearModule> liveZoomStops(List<BackCameraInfo> backCameras) {
        BackCameraInfo primary = primaryBack(backCameras);
        if (primary == null || !primary.hasZoomRatioRange) return Collections.emptyList();
        List<RearModule> stops = new ArrayList<>();
        for (RearModule m : discoverRearModules(backCameras)) {
            if (!primary.id.equals(m.cameraId)) continue;
            if (m.kind == ModuleKind.AUTO) {
                stops.add(new RearModule(m.key, m.kind, m.cameraId, 1.0f, m.focalLengthMm, 1.0f, true, m.equiv35mm));
            } else if ((m.kind == ModuleKind.ULTRA_WIDE || m.kind == ModuleKind.TELEPHOTO)
                    && m.viaZoomRatio && m.zoomRatio != null) {
                stops.add(m);
            }
        }
        if (stops.size() < 2) return Collections.emptyList();
        Collections.sort(stops, new Comparator<RearModule>() {
            @Override
            public int compare(RearModule a, RearModule b) {
                return Float.compare(a.approxZoom, b.approxZoom);
            }
        });
        return stops;
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class CameraModulesTest {
    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertNear(float expected, float actual, String msg) {
        if (Math.abs(expected - actual) > 0.01f) {
            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void testInventoryFormatting() {
        List<String> allIds = Arrays.asList("0", "1", "2");
        CameraModules.PhysicalCameraInfo pUw = new CameraModules.PhysicalCameraInfo(
                "2", new float[] {2.2f}, 4.8f, 3.6f);
        CameraModules.PhysicalCameraInfo pMain = new CameraModules.PhysicalCameraInfo(
                "5", new float[] {6.3f}, 9.6f, 7.2f);
        CameraModules.BackCameraInfo logical = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Arrays.asList("5", "2"),
                Arrays.asList(pUw, pMain),
                new float[] {6.3f},
                9.6f,
                7.2f,
                true,
                0.6f,
                10.0f,
                10.0f);
        CameraModules.BackCameraInfo legacy = new CameraModules.BackCameraInfo(
                "2",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[0],
                0f,
                0f,
                false,
                0f,
                0f,
                0f);

        List<String> logs = CameraModules.formatInventoryLogs(allIds, Arrays.asList(logical, legacy));
        assertEquals(3, logs.size(), "inventory line count");
        assertTrue(logs.get(0).contains("allIds=[0, 1, 2]"), "allIds line");
        String line1 = logs.get(1);
        assertTrue(line1.contains("id=0"), "id=0");
        assertTrue(line1.contains("logical=true"), "logical=true");
        assertTrue(line1.contains("physicalIds=[2, 5]"), "sorted physicalIds");
        assertTrue(line1.contains("focalLengths=[6.3mm]"), "focalLengths");
        assertTrue(line1.contains("sensorSize=9.6x7.2mm"), "sensorSize");
        assertTrue(line1.contains("zoomRatioRange=[0.6, 10]"), "zoomRatioRange");
        assertTrue(line1.contains("maxDigitalZoom=10"), "maxDigitalZoom");
        assertTrue(line1.contains("physicalDetails=[2:focal=[2.2mm] sensor=4.8x3.6mm"), "physicalDetails");

        String line2 = logs.get(2);
        assertTrue(line2.contains("id=2"), "id=2");
        assertTrue(line2.contains("logical=false"), "logical=false");
        assertTrue(line2.contains("physicalIds=[]"), "empty physicalIds");
        assertTrue(line2.contains("sensorSize=n/a"), "missing sensorSize");
        assertTrue(line2.contains("zoomRatioRange=n/a"), "missing zoomRatioRange");
        assertTrue(line2.contains("maxDigitalZoom=n/a"), "missing maxDigitalZoom");
        assertTrue(!line2.contains("physicalDetails="), "no physicalDetails when empty");
    }

    private static void testLogicalWithExposedPhysicalIds() {
        CameraModules.PhysicalCameraInfo uw = new CameraModules.PhysicalCameraInfo(
                "2", new float[] {2.2f}, 4.8f, 3.6f);
        CameraModules.PhysicalCameraInfo main = new CameraModules.PhysicalCameraInfo(
                "5", new float[] {6.3f}, 9.6f, 7.2f);
        CameraModules.PhysicalCameraInfo tele3 = new CameraModules.PhysicalCameraInfo(
                "6", new float[] {18.9f}, 9.6f, 7.2f);
        CameraModules.PhysicalCameraInfo tele5 = new CameraModules.PhysicalCameraInfo(
                "7", new float[] {31.5f}, 9.6f, 7.2f);
        CameraModules.BackCameraInfo cam = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Arrays.asList("2", "5", "6", "7"),
                Arrays.asList(uw, main, tele3, tele5),
                new float[] {6.3f},
                9.6f,
                7.2f,
                true,
                0.6f,
                100.0f,
                10.0f);
        List<CameraModules.BackCameraInfo> list = Collections.singletonList(cam);
        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertEquals(4, modules.size(), "exposed physical modules count");
        assertEquals(CameraModules.KEY_AUTO, modules.get(0).key, "module 0 auto");
        assertEquals(CameraModules.ModuleKind.ULTRA_WIDE, modules.get(1).kind, "module 1 UW");
        assertEquals("zoom:0.6", modules.get(1).key, "UW key");
        assertNear(2.2f, modules.get(1).focalLengthMm, "UW focal");
        assertEquals(CameraModules.ModuleKind.TELEPHOTO, modules.get(2).kind, "module 2 3x");
        assertEquals("zoom:3", modules.get(2).key, "3x key");
        assertEquals(CameraModules.ModuleKind.TELEPHOTO, modules.get(3).kind, "module 3 5x");
        assertEquals("zoom:5", modules.get(3).key, "5x key");

        CameraModules.Selection teleSel = CameraModules.selectRear(list, false, "zoom:3");
        assertEquals("0", teleSel.cameraId, "tele uses logical id 0");
        assertNear(3.0f, teleSel.zoomRatio, "tele zoomRatio 3.0");
        assertTrue(!teleSel.fallback, "tele not fallback");
        assertTrue(!teleSel.isPrimaryDefault, "tele is not primary default");
    }

    private static void testLogicalWithHiddenPhysicalIds() {
        CameraModules.BackCameraInfo cam = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {5.4f},
                7.2f,
                5.4f,
                true,
                0.5f,
                10.0f,
                10.0f);
        List<CameraModules.BackCameraInfo> list = Collections.singletonList(cam);
        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertEquals(5, modules.size(), "hidden physical modules: auto, 0.5x, 2x, 3x, 5x");
        assertEquals("auto", modules.get(0).key, "auto");
        assertEquals("zoom:0.5", modules.get(1).key, "0.5x");
        assertEquals("zoom:2", modules.get(2).key, "2x");
        assertEquals("zoom:3", modules.get(3).key, "3x");
        assertEquals("zoom:5", modules.get(4).key, "5x");

        CameraModules.Selection uwSel = CameraModules.selectRear(list, false, "zoom:0.5");
        assertEquals("0", uwSel.cameraId, "uw logical id");
        assertNear(0.5f, uwSel.zoomRatio, "uw zoomRatio 0.5");
        assertTrue(!uwSel.fallback, "uw not fallback");

        CameraModules.Selection teleSel = CameraModules.selectRear(list, false, "zoom:2");
        assertEquals("0", teleSel.cameraId, "tele logical id");
        assertNear(2.0f, teleSel.zoomRatio, "tele zoomRatio 2.0");

        CameraModules.Selection guestUw = CameraModules.selectRear(list, true, "auto");
        assertEquals("0", guestUw.cameraId, "guest uw logical id");
        assertNear(0.5f, guestUw.zoomRatio, "guest uw zoomRatio 0.5");
    }

    private static void testStandaloneBackCameras() {
        CameraModules.BackCameraInfo main = new CameraModules.BackCameraInfo(
                "0",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {6.0f},
                8.0f,
                6.0f,
                true,
                1.0f,
                8.0f,
                8.0f);
        CameraModules.BackCameraInfo uw = new CameraModules.BackCameraInfo(
                "2",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {2.0f},
                4.8f,
                3.6f,
                false,
                0f,
                0f,
                4.0f);
        CameraModules.BackCameraInfo tele = new CameraModules.BackCameraInfo(
                "3",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {18.0f},
                8.0f,
                6.0f,
                false,
                0f,
                0f,
                4.0f);
        List<CameraModules.BackCameraInfo> list = Arrays.asList(main, uw, tele);
        assertEquals("2", CameraModules.standaloneUltraWide(list).id, "standalone UW id");

        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertTrue(modules.size() >= 5, "auto + zoom tele + standalone uw + standalone tele");
        boolean foundId2 = false, foundId3 = false;
        for (CameraModules.RearModule m : modules) {
            if ("id:2".equals(m.key)) {
                foundId2 = true;
                assertEquals(CameraModules.ModuleKind.ULTRA_WIDE, m.kind, "id:2 is UW");
            } else if ("id:3".equals(m.key)) {
                foundId3 = true;
                assertEquals(CameraModules.ModuleKind.TELEPHOTO, m.kind, "id:3 is Tele");
            }
        }
        assertTrue(foundId2 && foundId3, "standalone UW and Tele discovered");

        CameraModules.Selection guestUw = CameraModules.selectRear(list, true, "auto");
        assertEquals("2", guestUw.cameraId, "guest stream 6 picks standalone id=2");
        assertEquals(null, guestUw.zoomRatio, "standalone id has null zoomRatio");

        CameraModules.Selection legacyUw = CameraModules.selectRear(
                list, false, CameraModules.KEY_LEGACY_ULTRAWIDE);
        assertEquals("2", legacyUw.cameraId, "legacy prefer_wide picks standalone id=2");
        assertEquals(null, legacyUw.zoomRatio, "legacy prefer_wide standalone zoom null");

        CameraModules.Selection id3 = CameraModules.selectRear(list, false, "id:3");
        assertEquals("3", id3.cameraId, "explicit id:3");
        assertTrue(!id3.fallback, "id:3 not fallback");

        CameraModules.Selection zoomUwFallback = CameraModules.selectRear(list, false, "zoom:0.6");
        assertEquals("2", zoomUwFallback.cameraId, "zoom:0.6 without <1x falls back to standalone UW id=2");
        assertTrue(zoomUwFallback.fallback, "marked fallback");
    }

    private static void testLegacyMigrationAndSingleCameraFallbacks() {
        assertEquals(CameraModules.KEY_LEGACY_ULTRAWIDE,
                CameraModules.effectivePreference(null, true), "null + preferWide -> ultrawide");
        assertEquals(CameraModules.KEY_AUTO,
                CameraModules.effectivePreference(null, false), "null + !preferWide -> auto");
        assertEquals("zoom:3",
                CameraModules.effectivePreference("zoom:3", true), "explicit pref overrides legacy");

        CameraModules.BackCameraInfo single = new CameraModules.BackCameraInfo(
                "0",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {4.2f},
                5.6f,
                4.2f,
                false,
                0f,
                0f,
                4.0f);
        List<CameraModules.BackCameraInfo> list = Collections.singletonList(single);
        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertEquals(1, modules.size(), "single legacy camera has only AUTO module");
        assertEquals(CameraModules.KEY_AUTO, modules.get(0).key, "single module key");

        assertEquals(null, CameraModules.selectRear(list, true, "auto"), "guest wide unavailable");

        for (String stale : new String[] {"zoom:0.5", "zoom:3", "id:9", "invalid", CameraModules.KEY_LEGACY_ULTRAWIDE}) {
            CameraModules.Selection sel = CameraModules.selectRear(list, false, stale);
            assertEquals("0", sel.cameraId, "fallback primary id for " + stale);
            assertEquals(null, sel.zoomRatio, "fallback null zoomRatio for " + stale);
            assertTrue(sel.fallback, "fallback flag for " + stale);
            assertTrue(sel.isPrimaryDefault, "isPrimaryDefault for " + stale);
        }
    }

    private static void testClampingAndSelectionHelpers() {
        CameraModules.BackCameraInfo cam = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {5.0f},
                7.2f,
                5.4f,
                true,
                0.6f,
                4.0f,
                4.0f);
        List<CameraModules.BackCameraInfo> list = Collections.singletonList(cam);
        CameraModules.Selection clampedHigh = CameraModules.selectRear(list, false, "zoom:5");
        assertEquals("0", clampedHigh.cameraId, "clamped high id");
        assertNear(4.0f, clampedHigh.zoomRatio, "clamped high to max 4.0");
        assertTrue(clampedHigh.fallback, "clamped high marks fallback");

        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertEquals(1, CameraModules.selectedIndex(modules, CameraModules.KEY_LEGACY_ULTRAWIDE),
                "legacy ultrawide maps to UW module index");
        assertEquals(0, CameraModules.selectedIndex(modules, "missing"),
                "unknown pref maps to index 0");
        assertTrue(CameraModules.isUltraWideSelection(modules, "zoom:0.6"), "zoom:0.6 is UW");
        assertTrue(CameraModules.isUltraWideSelection(modules, CameraModules.KEY_LEGACY_ULTRAWIDE),
                "legacy key is UW");
        assertTrue(!CameraModules.isUltraWideSelection(modules, "zoom:2"), "zoom:2 is not UW");
        assertTrue(!CameraModules.isUltraWideSelection(modules, CameraModules.KEY_AUTO), "auto is not UW");
    }

    private static void testLogicalAscendingFocalLengths() {
        CameraModules.PhysicalCameraInfo uw = new CameraModules.PhysicalCameraInfo(
                "2", new float[] {1.86f}, 4.8f, 3.6f);
        CameraModules.PhysicalCameraInfo main = new CameraModules.PhysicalCameraInfo(
                "5", new float[] {5.43f}, 8.0f, 6.0f);
        CameraModules.PhysicalCameraInfo tele = new CameraModules.PhysicalCameraInfo(
                "6", new float[] {18.2f}, 8.0f, 6.0f);
        CameraModules.BackCameraInfo logical = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Arrays.asList("2", "5", "6"),
                Arrays.asList(uw, main, tele),
                new float[] {1.86f, 5.43f, 18.2f},
                8.0f,
                6.0f,
                true,
                0.6f,
                30.0f,
                10.0f);
        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(Collections.singletonList(logical));
        assertEquals(3, modules.size(), "ascending logical focals should yield auto, UW, and 1 tele");
        assertEquals(CameraModules.KEY_AUTO, modules.get(0).key, "auto");
        assertEquals(CameraModules.ModuleKind.ULTRA_WIDE, modules.get(1).kind, "UW");
        assertEquals("zoom:0.6", modules.get(1).key, "UW key");
        assertNear(1.86f, modules.get(1).focalLengthMm, "UW focal");
        assertEquals(CameraModules.ModuleKind.TELEPHOTO, modules.get(2).kind, "tele");
        assertEquals("zoom:3.4", modules.get(2).key, "tele zoom ratio");
        assertNear(18.2f, modules.get(2).focalLengthMm, "tele focal (not 1x 5.43mm)");

        CameraModules.BackCameraInfo standaloneUw = new CameraModules.BackCameraInfo(
                "3",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {1.9f},
                4.8f,
                3.6f,
                false,
                0f,
                0f,
                4.0f);
        CameraModules.BackCameraInfo detectedUw = CameraModules.standaloneUltraWide(
                Arrays.asList(logical, standaloneUw));
        assertTrue(detectedUw != null, "standaloneUltraWide finds UW against 1x main even with ascending focals");
        assertEquals("3", detectedUw.id, "standaloneUltraWide id");
    }

    private static void testSamsungS26UltraTopology() {
        CameraModules.PhysicalCameraInfo p2 = new CameraModules.PhysicalCameraInfo(
                "2", new float[] {2.2f}, 5.71f, 4.28f);
        CameraModules.PhysicalCameraInfo p5 = new CameraModules.PhysicalCameraInfo(
                "5", new float[] {6.5f}, 9.79f, 7.34f);
        CameraModules.PhysicalCameraInfo p6 = new CameraModules.PhysicalCameraInfo(
                "6", new float[] {7.0f}, 3.65f, 2.74f);
        CameraModules.PhysicalCameraInfo p7 = new CameraModules.PhysicalCameraInfo(
                "7", new float[] {18.6f}, 5.71f, 4.28f);
        CameraModules.BackCameraInfo logical = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Arrays.asList("2", "5", "6", "7"),
                Arrays.asList(p2, p5, p6, p7),
                new float[] {6.5f},
                9.79f,
                7.34f,
                true,
                0.6f,
                10.0f,
                8.0f);
        CameraModules.BackCameraInfo standalone2 = new CameraModules.BackCameraInfo(
                "2",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {2.2f},
                5.71f,
                4.28f,
                true,
                1.0f,
                8.0f,
                8.0f);
        List<CameraModules.BackCameraInfo> list = Arrays.asList(logical, standalone2);
        List<CameraModules.RearModule> modules = CameraModules.discoverRearModules(list);
        assertEquals(4, modules.size(), "SM-S948B yields auto, 0.6x, 3x, 5x without duplicate id:2");
        assertEquals("auto", modules.get(0).key, "auto");
        assertEquals("zoom:0.6", modules.get(1).key, "0.6x UW");
        assertEquals("zoom:3", modules.get(2).key, "2.89x snaps to 3x");
        assertNear(7.0f, modules.get(2).focalLengthMm, "3x focal");
        assertEquals("zoom:5", modules.get(3).key, "4.90x snaps to 5x");
        assertNear(18.6f, modules.get(3).focalLengthMm, "5x focal");

        CameraModules.Selection s3 = CameraModules.selectRear(list, false, "zoom:3");
        assertEquals("0", s3.cameraId, "zoom:3 id");
        assertNear(3.0f, s3.zoomRatio, "zoom:3 ratio");
        CameraModules.Selection s5 = CameraModules.selectRear(list, false, "zoom:5");
        assertEquals("0", s5.cameraId, "zoom:5 id");
        assertNear(5.0f, s5.zoomRatio, "zoom:5 ratio");
        CameraModules.Selection explicitId2 = CameraModules.selectRear(list, false, "id:2");
        assertEquals("2", explicitId2.cameraId, "explicit id:2 still works");
        assertEquals(null, explicitId2.zoomRatio, "explicit id:2 null zoom");

        CameraModules.RearModule logicalTele = CameraModules.logicalTelephotoModule(list);
        assertTrue(logicalTele != null, "SM-S948B logicalTelephotoModule found");
        assertEquals("zoom:5", logicalTele.key, "logical tele defaults to zoom:5");
        assertNear(5.0f, logicalTele.zoomRatio, "logical tele zoomRatio 5.0");
        assertNear(18.6f, logicalTele.focalLengthMm, "logical tele focal 18.6");
        assertEquals("0", logicalTele.cameraId, "logical tele cameraId 0");

        CameraModules.RearModule logicalTele3 = CameraModules.logicalTelephotoModule(list, "zoom:3");
        assertTrue(logicalTele3 != null, "SM-S948B logicalTelephotoModule(zoom:3) found");
        assertEquals("zoom:3", logicalTele3.key, "logical tele pref zoom:3");
        assertNear(3.0f, logicalTele3.zoomRatio, "logical tele zoomRatio 3.0");
        assertNear(7.0f, logicalTele3.focalLengthMm, "logical tele focal 7.0");

        CameraModules.RearModule logicalTele5 = CameraModules.logicalTelephotoModule(list, "zoom:5");
        assertTrue(logicalTele5 != null, "SM-S948B logicalTelephotoModule(zoom:5) found");
        assertEquals("zoom:5", logicalTele5.key, "logical tele pref zoom:5");
        assertNear(5.0f, logicalTele5.zoomRatio, "logical tele zoomRatio 5.0");
        assertNear(18.6f, logicalTele5.focalLengthMm, "logical tele focal 18.6");

        List<CameraModules.RearModule> stops = CameraModules.liveZoomStops(list);
        assertEquals(4, stops.size(), "liveZoomStops returns 0.6x, 1x, 3x, 5x");
        assertNear(0.6f, stops.get(0).zoomRatio, "stop 0 is 0.6x");
        assertEquals(13, stops.get(0).equiv35mm, "stop 0 is 13mm");
        assertNear(1.0f, stops.get(1).zoomRatio, "stop 1 is 1x");
        assertEquals(23, stops.get(1).equiv35mm, "stop 1 is 23mm");
        assertNear(3.0f, stops.get(2).zoomRatio, "stop 2 is 3x");
        assertEquals(66, stops.get(2).equiv35mm, "stop 2 is 66mm");
        assertNear(5.0f, stops.get(3).zoomRatio, "stop 3 is 5x");
        assertEquals(113, stops.get(3).equiv35mm, "stop 3 is 113mm");
    }

    private static void testLogicalTelephotoModuleCases() {
        CameraModules.BackCameraInfo hiddenLogical = new CameraModules.BackCameraInfo(
                "0",
                true,
                true,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {5.4f},
                7.2f,
                5.4f,
                true,
                0.5f,
                10.0f,
                10.0f);
        CameraModules.RearModule hiddenTele = CameraModules.logicalTelephotoModule(
                Collections.singletonList(hiddenLogical));
        assertTrue(hiddenTele != null, "hidden physical logical camera exposes zoom:2 tele");
        assertEquals("zoom:2", hiddenTele.key, "hidden logical tele key");

        CameraModules.BackCameraInfo singleRear = new CameraModules.BackCameraInfo(
                "0",
                true,
                false,
                Collections.<String>emptyList(),
                Collections.<CameraModules.PhysicalCameraInfo>emptyList(),
                new float[] {4.2f},
                5.6f,
                4.2f,
                true,
                1.0f,
                4.0f,
                4.0f);
        assertEquals(null, CameraModules.logicalTelephotoModule(Collections.singletonList(singleRear)),
                "single rear camera must not expose fake telephoto");
    }

    public static void main(String[] args) {
        testInventoryFormatting();
        testLogicalWithExposedPhysicalIds();
        testLogicalWithHiddenPhysicalIds();
        testStandaloneBackCameras();
        testLegacyMigrationAndSingleCameraFallbacks();
        testClampingAndSelectionHelpers();
        testLogicalAscendingFocalLengths();
        testSamsungS26UltraTopology();
        testLogicalTelephotoModuleCases();
        System.out.println("CameraModules OK");
    }
}

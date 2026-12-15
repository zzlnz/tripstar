package com.zkry.trip.dto;

/**
 * 行程出行方式：只保留两种口径。
 *
 * <p>{@code drive} 覆盖自驾、打车、网约车与包车；{@code transit} 只含公共交通 + 步行。
 * 旧行程可能仍保存“步行 + 地铁”“混合出行”等文本，统一在这里做映射。
 */
public final class TripTransportMode {

    public static final String DRIVE = "drive";
    public static final String TRANSIT = "transit";

    private TripTransportMode() {
    }

    public static String normalize(String mode, String transportation) {
        String value = mode == null ? "" : mode.trim().toLowerCase();
        if (DRIVE.equals(value) || TRANSIT.equals(value)) {
            return value;
        }
        String text = transportation == null ? "" : transportation;
        if (text.contains("自驾") || text.contains("打车") || text.contains("网约车") || text.contains("包车")) {
            return DRIVE;
        }
        return TRANSIT;
    }

    public static boolean isDrive(String mode) {
        return DRIVE.equals(normalize(mode, null));
    }

    public static String label(String mode) {
        return isDrive(mode) ? "自驾 / 打车" : "公共交通";
    }
}

package com.linklike.offline;

import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Produces the exact HTTP response headers consumed by:
 *   - APICommon.ApiCommonPostProcess (x-res-version, x-server-date)
 *   - CommonApiCache.UpdateFromCommonHeader (name [UTF-8 Base64], fan_level, jewel_free,
 *     jewel_paid_google, user_stamina [strict JSON], launcher_info [all 12 keys = 1])
 */
public final class CommonHeaders {
    private static final String LAUNCHER_ALL_RELEASED =
        "{\"quest_live_status\":1,\"school_idol_show_status\":1,\"archive_status\":1," +
        "\"gacha_status\":1,\"activity_status\":1,\"shop_status\":1,\"sisca_store_status\":1," +
        "\"friend_status\":1,\"mission_status\":1,\"present_box_status\":1,\"circle_status\":1," +
        "\"information_status\":1,\"collection_status\":1,\"comic_status\":1," +
        "\"sticker_status\":1,\"deck_status\":1,\"train_status\":1}";

    private static final String STAMINA_FULL =
        "{\"stamina_now\":999,\"stamina_max\":999,\"stamina_recovery_time\":null}";

    private CommonHeaders() {}

    public static Map<String, String> build(SaveStore store, ConfigStore config) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("x-res-version", ConfigStore.RESOURCE_VERSION);
        h.put("x-server-date", config != null ? config.getEffectiveServerDateIso() : ConfigStore.SERVER_DATE_ISO);

        String playerName = store.getPlayerName();
        String nameB64 = Base64.encodeToString(playerName.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        h.put("name", nameB64);
        h.put("fan_level", String.valueOf(store.getEffectiveFanLevel(config)));
        h.put("presentbox_count", "0");
        h.put("jewel_free", String.valueOf(store.getJewelFree()));
        h.put("jewel_paid_google", String.valueOf(store.getJewelPaid()));
        h.put("user_stamina", STAMINA_FULL);
        h.put("launcher_info", LAUNCHER_ALL_RELEASED);
        h.put("is_already_read_friend_request", "false");
        h.put("is_already_read_shop_new_arrival", "true");
        h.put("is_grand_prix_open", "true");
        h.put("is_circle_invite_user", "false");
        h.put("is_circle_approve_user", "false");
        h.put("is_circle_dissolution_user", "false");
        h.put("is_already_read_sisca_shop_new_arrival", "true");
        h.put("is_already_read_membership_new_arrival", "true");
        h.put("is_already_read_petal_exchange_new_arrival", "true");
        h.put("is_already_read_item_store_new_arrival", "true");
        h.put("new_gacha_unreadable_type", "0");
        h.put("latest_chat_order_id", "0");
        h.put("exists_circle_approval_pending_from_user", "false");
        h.put("is_party_gacha_underway", "false");
        h.put("chapter_rank_id", "6");
        return h;
    }
}

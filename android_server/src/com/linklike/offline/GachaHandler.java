package com.linklike.offline;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M3 Historical Gacha simulator covering all 11 /v1/gacha/* routes.
 *
 * Derives historically accurate per-banner pools directly from masterdata_ro.sqlite:
 *   - Strict safety guard: excludes DR (Rarity=8, zero CardGetMovieSettings / .usm),
 *     Event rewards (LimitedType=101), and cards without UnitCharacters so Gacha
 *     animation never throws NRE / hangs on NOW LOADING.
 *   - Strict era & category isolation: each banner only drops cards released up to its
 *     StartTime (plus explicit PickUp/Exchange cards), isolating BR to each member's
 *     BIRTHDAY banner, LR to LEGENDARY, mUR/mSR to DREAM INTERLUDE, PARTY! to PARTY!,
 *     Collab to Collab, Unit Welcome to that unit, and 103rd/104th ticket pools.
 *   - Exact pull counts & guarantees from GiftBonusGachas / GiftlessGachas / TicketOnlyGachas
 *     (including 10-pull PaidSIsCaOnly PREMIUM PopId=301 & UR1枚以上確定 banners).
 */
public final class GachaHandler {
    private static final long TICKS_2023_05_20 = 638201376000000000L; // 2023-05-20T00:00:00Z
    private static final long TICKS_2024_04_13 = 638485632000000000L; // 2024-04-13T00:00:00Z (104th debut)
    private static final long TICKS_2024_12_31 = 638712000000000000L; // 2024-12-31T00:00:00Z (placeholder fix)
    private static final long TICKS_2025_04_10 = 638798400000000000L; // 2025-04-10T00:00:00Z (105th debut)
    private static final long TICKS_PLACEHOLDER_THRESHOLD = 641000000000000000L;

    private static final int ORDER_104_START = 10360000;
    private static final int ORDER_105_START = 10383400;

    private final SaveStore store;
    private final ConfigStore config;
    private final SecureRandom rng = new SecureRandom();

    private static final class CardInfo {
        final int cardId;
        final int seriesId;
        final int rarity;       // 3=R, 4=SR, 5=UR, 7=LR, 9=BR, 94=mSR, 95=mUR
        final int limitedType;  // 0=perm, 1..4=Season, 5=Grad, 9=BR, 11=Party, 201..204=Collab
        final int charId;
        final int orderId;
        final String name;
        final String rarityStr;
        final boolean hasMovie;
        final boolean hasUnit;
        long releaseTime;

        CardInfo(int cardId, int seriesId, int rarity, int limitedType, int charId,
                 int orderId, String name, String rarityStr, boolean hasMovie, boolean hasUnit) {
            this.cardId = cardId;
            this.seriesId = seriesId;
            this.rarity = rarity;
            this.limitedType = limitedType;
            this.charId = charId;
            this.orderId = orderId;
            this.name = name;
            this.rarityStr = rarityStr;
            this.hasMovie = hasMovie;
            this.hasUnit = hasUnit;
        }

        boolean isUrTier() {
            return rarity == 5 || rarity == 7 || rarity == 9 || rarity == 95;
        }

        boolean isSrTier() {
            return rarity == 4 || rarity == 94;
        }

        boolean isRTier() {
            return rarity == 3 || rarity == 93;
        }
    }

    private static final class BannerPool {
        final int seriesId;
        final int gachaType;
        final boolean isParty;
        final int singleTimes;
        final int consectiveTimes;
        final int paidTimes;
        final int ticketTimes;
        final int singlePopId;
        final int consectivePopId;
        final int paidPopId;
        final int ticketPopId;
        final boolean nameForcesUrGuarantee;
        final boolean noUrInNormalSlots; // e.g., 1050317 PRIME SELECTION (slots 1-9 SR/R, slot 10 UR)

        final List<Integer> urPickups;
        final List<Integer> srPickups;
        final List<Integer> urRegular;
        final List<Integer> srRegular;
        final List<Integer> rRegular;
        final List<Integer> urGuaranteedPool;

        BannerPool(int seriesId, int gachaType, boolean isParty,
                   int singleTimes, int consectiveTimes, int paidTimes, int ticketTimes,
                   int singlePopId, int consectivePopId, int paidPopId, int ticketPopId,
                   boolean nameForcesUrGuarantee, boolean noUrInNormalSlots,
                   List<Integer> urPickups, List<Integer> srPickups,
                   List<Integer> urRegular, List<Integer> srRegular,
                   List<Integer> rRegular, List<Integer> urGuaranteedPool) {
            this.seriesId = seriesId;
            this.gachaType = gachaType;
            this.isParty = isParty;
            this.singleTimes = singleTimes;
            this.consectiveTimes = consectiveTimes;
            this.paidTimes = paidTimes;
            this.ticketTimes = ticketTimes;
            this.singlePopId = singlePopId;
            this.consectivePopId = consectivePopId;
            this.paidPopId = paidPopId;
            this.ticketPopId = ticketPopId;
            this.nameForcesUrGuarantee = nameForcesUrGuarantee;
            this.noUrInNormalSlots = noUrInNormalSlots;
            this.urPickups = urPickups;
            this.srPickups = srPickups;
            this.urRegular = urRegular;
            this.srRegular = srRegular;
            this.rRegular = rRegular;
            this.urGuaranteedPool = urGuaranteedPool;
        }

        int getPullCount(int purchaseType) {
            switch (purchaseType) {
                case 1: return Math.max(1, singleTimes);
                case 2: return Math.max(1, consectiveTimes);
                case 3: return Math.max(1, paidTimes);
                case 4: return 1;
                case 5: return Math.max(1, ticketTimes > 0 ? ticketTimes : consectiveTimes);
                default: return 10;
            }
        }

        int getActivePopId(int purchaseType) {
            switch (purchaseType) {
                case 1: return singlePopId;
                case 2: return consectivePopId;
                case 3: return paidPopId;
                case 5: return ticketPopId > 0 ? ticketPopId : consectivePopId;
                default: return 0;
            }
        }

        boolean isGuaranteedUr(int purchaseType, int count) {
            if (count < 10) return false;
            return getActivePopId(purchaseType) == 301 || nameForcesUrGuarantee;
        }

        boolean isGuaranteedSrPlus(int purchaseType, int count) {
            if (count < 10) return false;
            int pop = getActivePopId(purchaseType);
            return pop == 201 || pop == 301 || nameForcesUrGuarantee || count >= 10;
        }
    }

    // Master caches initialized once from masterdata_ro.sqlite
    private volatile boolean initialized = false;
    private List<CardInfo> allEligibleCards;
    private Map<Integer, CardInfo> cardById;
    private Map<Integer, Integer> seriesToBaseCardId;
    private Map<Integer, String> cardNames;
    private Map<Integer, String> cardRarityStr;
    private Set<Integer> movieCardIds;
    private Set<Integer> unitCharIds;
    private final Map<Integer, BannerPool> bannerPoolCache = new ConcurrentHashMap<>();

    public GachaHandler(SaveStore store, ConfigStore config) {
        this.store = store;
        this.config = config;
    }

    public JSONObject handle(String path, JSONObject req) throws Exception {
        ensurePools();
        switch (path) {
            case "/v1/gacha/get_series_list":
                return handleGetSeriesList();
            case "/v1/gacha/get_lottery_chance":
                return handleGetLotteryChance(req);
            case "/v1/gacha/set_purchase":
                return handleSetPurchase(req);
            case "/v1/gacha/get_history":
                return handleGetHistory();
            case "/v1/gacha/get_guarantee_point_list":
                return handleGetGuaranteePointList(req);
            case "/v1/gacha/set_guarantee_point_exchange":
                return handleSetGuaranteePointExchange(req);
            case "/v1/gacha/get_exchange_card_list":
            case "/v1/gacha/get_exchange_card_having_list":
                return handleGetExchangeCardList(req);
            case "/v1/gacha/set_prize_receive":
                return handleSetPrizeReceive(req);
            case "/v1/gacha/set_select_ticket_exchange":
                return M1ApiHandler.obj("receipt_items", new JSONArray());
            case "/v1/gacha/confirm_ticket_expired_time":
                return new JSONObject();
            case "/v1/webview/gacha/get_detail":
                return handleWebviewGachaDetail(req);
            case "/v1/webview/gacha/get_select_card_list":
                return handleGetExchangeCardList(req);
            default:
                return null;
        }
    }

    private static long normalizeGachaStartTime(long st) {
        if (st <= 0) return TICKS_2023_05_20;
        if (st > TICKS_PLACEHOLDER_THRESHOLD) return TICKS_2024_12_31;
        return st;
    }

    private static long memberDebutTime(int charId) {
        if (charId == 1041 || charId == 1042 || charId == 1043 || charId == 1044) return TICKS_2024_04_13;
        if (charId == 1051 || charId == 1052 || charId == 1053 || charId == 1054 || charId == 1055) return TICKS_2025_04_10;
        return TICKS_2023_05_20;
    }

    private static String rarityToLabel(int rar) {
        switch (rar) {
            case 3: return "R";
            case 4: return "SR";
            case 5: return "UR";
            case 7: return "LR";
            case 8: return "DR";
            case 9: return "BR";
            case 93: return "mR";
            case 94: return "mSR";
            case 95: return "mUR";
            case 99: return "mBR";
            default: return "UR";
        }
    }

    private synchronized void ensurePools() {
        if (initialized) return;
        allEligibleCards = new ArrayList<>();
        cardById = new HashMap<>();
        seriesToBaseCardId = new HashMap<>();
        cardNames = new HashMap<>();
        cardRarityStr = new HashMap<>();
        movieCardIds = new HashSet<>();
        unitCharIds = new HashSet<>();

        SQLiteDatabase mdb = store.master();
        if (mdb == null) return;

        // 1. Load safety sets: CardGetMovieSettings & UnitCharacters
        try (Cursor c = mdb.rawQuery("SELECT Id FROM CardGetMovieSettings", null)) {
            while (c.moveToNext()) movieCardIds.add(c.getInt(0));
        } catch (Exception ignored) {}
        try (Cursor c = mdb.rawQuery("SELECT DISTINCT CharactersId FROM UnitCharacters", null)) {
            while (c.moveToNext()) unitCharIds.add(c.getInt(0));
        } catch (Exception ignored) {}

        // 2. Load all playable base cards (Evolution0Id, or Evolution1Id when Evolution0Id==0)
        Map<Integer, CardInfo> bySeries = new HashMap<>();
        String sql =
            "SELECT d.Id, d.CardSeriesId, d.Rarity, s.LimitedType, d.CharactersId, d.OrderId, d.Name " +
            "FROM CardDatas d INNER JOIN CardSeries s ON d.Id = COALESCE(NULLIF(s.Evolution0Id, 0), s.Evolution1Id) " +
            "WHERE (s.Evolution0Id > 0 OR s.Evolution1Id > 0) AND d.Name != '？？？' ORDER BY d.OrderId, d.Id";
        try (Cursor c = mdb.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                int id = c.getInt(0);
                int sid = c.getInt(1);
                int rar = c.getInt(2);
                int lt = c.getInt(3);
                int ch = c.getInt(4);
                int ord = c.getInt(5);
                String name = M1ApiHandler.nonNull(c.getString(6));
                String rStr = rarityToLabel(rar);

                seriesToBaseCardId.put(sid, id);
                cardNames.put(id, name);
                cardRarityStr.put(id, rStr);

                // Exclude DR (Rarity=8: zero CardGetMovieSettings / .usm) and Event rewards (LT=101)
                if (rar == 8 || lt == 101) continue;
                boolean hasMovie = movieCardIds.contains(id);
                boolean hasUnit = unitCharIds.contains(ch);
                // Any UR-tier card MUST have CardGetMovieSettings and UnitCharacters to avoid Gacha NRE
                if ((rar == 5 || rar == 7 || rar == 9 || rar == 95) && (!hasMovie || !hasUnit)) continue;
                // Exclude non-unit cards (e.g. 19534010 Char 1053) from gacha drops for safety
                if (!hasUnit) continue;

                CardInfo ci = new CardInfo(id, sid, rar, lt, ch, ord, name, rStr, hasMovie, hasUnit);
                allEligibleCards.add(ci);
                cardById.put(id, ci);
                bySeries.put(sid, ci);
            }
        } catch (Exception ignored) {}

        // 3. Infer exact release timestamp for every card from GachaSeries PickUps + ExchangePointRate
        Map<Integer, Long> gachaStartMap = new HashMap<>();
        Map<Integer, Long> seriesFirstTime = new HashMap<>();
        try (Cursor c = mdb.rawQuery(
            "SELECT Id, StartTime, PickUpCardSeriesId_1, PickUpCardSeriesId_2, PickUpCardSeriesId_3, " +
            "PickUpCardSeriesId_4, PickUpCardSeriesId_5, PickUpCardSeriesId_6 FROM GachaSeries", null)) {
            while (c.moveToNext()) {
                int gid = c.getInt(0);
                long st = normalizeGachaStartTime(c.getLong(1));
                gachaStartMap.put(gid, st);
                for (int i = 2; i <= 7; i++) {
                    int psid = c.getInt(i);
                    if (psid > 0) {
                        Long cur = seriesFirstTime.get(psid);
                        if (cur == null || st < cur) seriesFirstTime.put(psid, st);
                    }
                }
            }
        } catch (Exception ignored) {}

        try (Cursor c = mdb.rawQuery(
            "SELECT GachaSeriesId, ExchangeItemId FROM ExchangePointRate WHERE ExchangeItemType=2", null)) {
            while (c.moveToNext()) {
                int gid = c.getInt(0);
                int cid = c.getInt(1);
                Long gt = gachaStartMap.get(gid);
                CardInfo ci = cardById.get(cid);
                if (gt != null && ci != null) {
                    Long cur = seriesFirstTime.get(ci.seriesId);
                    if (cur == null || gt < cur) seriesFirstTime.put(ci.seriesId, gt);
                }
            }
        } catch (Exception ignored) {}

        // Build OrderId -> releaseTime anchors (including set prefix OrderId/100)
        Map<Integer, Long> setPrefixTime = new HashMap<>();
        List<long[]> orderAnchors = new ArrayList<>();
        for (CardInfo ci : allEligibleCards) {
            Long t = seriesFirstTime.get(ci.seriesId);
            if (t != null) {
                ci.releaseTime = Math.max(t, memberDebutTime(ci.charId));
                int prefix = ci.orderId / 100;
                Long pt = setPrefixTime.get(prefix);
                if (pt == null || ci.releaseTime < pt) setPrefixTime.put(prefix, ci.releaseTime);
                // Ignore starter Dream Believers 103002xx for generic interpolation
                if (ci.orderId >= 10310000) {
                    orderAnchors.add(new long[]{ci.orderId, ci.releaseTime});
                }
            }
        }
        Collections.sort(orderAnchors, new Comparator<long[]>() {
            @Override
            public int compare(long[] a, long[] b) {
                return Long.compare(a[0], b[0]);
            }
        });

        // Fill remaining R / SR / 4 companion cards by exact set prefix or OrderId era/neighbor
        for (CardInfo ci : allEligibleCards) {
            if (ci.releaseTime > 0) continue;
            int prefix = ci.orderId / 100;
            Long pt = setPrefixTime.get(prefix);
            long inferred;
            if (pt != null) {
                inferred = pt;
            } else if (ci.orderId < ORDER_104_START) {
                // 103rd era R/SR
                inferred = TICKS_2023_05_20;
                for (long[] anc : orderAnchors) {
                    if (anc[0] <= ci.orderId) inferred = anc[1];
                    else break;
                }
            } else if (ci.orderId < ORDER_105_START) {
                inferred = TICKS_2024_04_13;
                for (long[] anc : orderAnchors) {
                    if (anc[0] <= ci.orderId) inferred = anc[1];
                    else break;
                }
            } else {
                inferred = TICKS_2025_04_10;
                for (long[] anc : orderAnchors) {
                    if (anc[0] <= ci.orderId) inferred = anc[1];
                    else break;
                }
            }
            ci.releaseTime = Math.max(inferred, memberDebutTime(ci.charId));
        }

        initialized = true;
    }

    private BannerPool getBannerPool(int seriesId) {
        BannerPool cached = bannerPoolCache.get(seriesId);
        if (cached != null) return cached;
        BannerPool built = buildBannerPool(seriesId);
        bannerPoolCache.put(seriesId, built);
        return built;
    }

    private BannerPool buildBannerPool(int seriesId) {
        SQLiteDatabase mdb = store.master();
        int gachaType = 1;
        String name = "";
        String notice = "";
        long startTime = TICKS_2023_05_20;
        int exPtId = 0;
        Set<Integer> pickupCardIds = new LinkedHashSet<>();

        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT GachaType, GachaSeriesName, NoticeText, StartTime, GachaExchangePointId, " +
                "PickUpCardSeriesId_1, PickUpCardSeriesId_2, PickUpCardSeriesId_3, " +
                "PickUpCardSeriesId_4, PickUpCardSeriesId_5, PickUpCardSeriesId_6 " +
                "FROM GachaSeries WHERE Id=?", new String[]{String.valueOf(seriesId)})) {
                if (c.moveToFirst()) {
                    gachaType = c.getInt(0);
                    name = M1ApiHandler.nonNull(c.getString(1));
                    notice = M1ApiHandler.nonNull(c.getString(2));
                    startTime = normalizeGachaStartTime(c.getLong(3));
                    exPtId = c.getInt(4);
                    for (int i = 5; i <= 10; i++) {
                        int psid = c.getInt(i);
                        if (psid > 0) {
                            Integer cid = seriesToBaseCardId.get(psid);
                            if (cid != null && cardById.containsKey(cid)) pickupCardIds.add(cid);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // Pull counts & PopIds from GiftBonusGachas / GiftlessGachas / TicketOnlyGachas
        int singleTimes = 1;
        int consectiveTimes = 10;
        int paidTimes = 1;
        int ticketTimes = 10;
        int singlePopId = 0;
        int consectivePopId = 201;
        int paidPopId = 101;
        int ticketPopId = 0;

        if (mdb != null) {
            boolean foundCfg = false;
            try (Cursor c = mdb.rawQuery(
                "SELECT SingleGachaPopId, ConsectiveGachaTimes, ConsectiveGachaPopId, PaidSIsCaOnlyGachaTimes, PaidSIsCaOnlyGachaaPopId " +
                "FROM GiftBonusGachas WHERE Id=?", new String[]{String.valueOf(seriesId)})) {
                if (c.moveToFirst()) {
                    singlePopId = c.getInt(0);
                    consectiveTimes = Math.max(1, c.getInt(1));
                    consectivePopId = c.getInt(2);
                    paidTimes = Math.max(1, c.getInt(3));
                    paidPopId = c.getInt(4);
                    foundCfg = true;
                }
            } catch (Exception ignored) {}

            if (!foundCfg) {
                try (Cursor c = mdb.rawQuery(
                    "SELECT SingleGachaPopId, ConsectiveGachaTimes, ConsectiveGachaPopId, PaidSIsCaOnlyGachaTimes, PaidSIsCaOnlyGachaaPopId " +
                    "FROM GiftlessGachas WHERE Id=?", new String[]{String.valueOf(seriesId)})) {
                    if (c.moveToFirst()) {
                        singlePopId = c.getInt(0);
                        consectiveTimes = c.getInt(1) > 0 ? c.getInt(1) : 10;
                        consectivePopId = c.getInt(2);
                        paidTimes = Math.max(1, c.getInt(3));
                        paidPopId = c.getInt(4);
                        foundCfg = true;
                    }
                } catch (Exception ignored) {}
            }

            if (!foundCfg) {
                try (Cursor c = mdb.rawQuery(
                    "SELECT ConsectiveGachaTimes, ButtonPopId FROM TicketOnlyGachas WHERE Id=?",
                    new String[]{String.valueOf(seriesId)})) {
                    if (c.moveToFirst()) {
                        ticketTimes = Math.max(1, c.getInt(0));
                        consectiveTimes = ticketTimes;
                        ticketPopId = c.getInt(1);
                        consectivePopId = ticketPopId;
                    }
                } catch (Exception ignored) {}
            }
        }

        // Featured exchangeable cards from ExchangePointRate for this specific banner
        Set<Integer> exchangeCardIds = new LinkedHashSet<>();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT ExchangeItemId FROM ExchangePointRate WHERE GachaSeriesId=? AND ExchangeItemType=2 ORDER BY Id",
                new String[]{String.valueOf(seriesId)})) {
                while (c.moveToNext()) {
                    int cid = c.getInt(0);
                    if (cardById.containsKey(cid)) exchangeCardIds.add(cid);
                }
            } catch (Exception ignored) {}
        }

        String uName = name.toUpperCase(Locale.US);
        boolean isBirthday = uName.contains("BIRTHDAY");
        boolean isLegendary = uName.contains("LEGENDARY");
        boolean isDreamInterlude = uName.contains("DREAM") && uName.contains("INTERLUDE");
        boolean isParty = uName.contains("PARTY!") || gachaType == 2 || gachaType == 8;
        boolean isGraduation = uName.contains("GRADUATION");
        boolean isMemory = uName.contains("MEMORY");
        boolean isPremium = uName.contains("PREMIUM") || uName.contains("PRIME");
        boolean isStandard = uName.contains("STANDARD");
        boolean is25Anniv = uName.contains("2.5TH ANNIVERSARY");
        boolean nameForcesUrGuarantee = name.contains("UR1枚以上確定") || name.contains("UR確定");
        boolean noUrInNormalSlots = notice.contains("1~9枚目ではURカードは排出されません");

        // Determine restricted character set for Birthday / Unit Welcome banners
        Set<Integer> allowedChars = null;
        if (isBirthday) {
            allowedChars = new HashSet<>();
            for (int cid : pickupCardIds) {
                CardInfo ci = cardById.get(cid);
                if (ci != null) allowedChars.add(ci.charId);
            }
            if (allowedChars.isEmpty()) allowedChars = null;
        } else if (seriesId == 1000601 || uName.contains("CERISE BOUQUET")) {
            allowedChars = new HashSet<>();
            allowedChars.add(1021); allowedChars.add(1031); allowedChars.add(1041);
        } else if (seriesId == 1000602 || uName.contains("DOLLCHESTRA")) {
            allowedChars = new HashSet<>();
            allowedChars.add(1022); allowedChars.add(1032); allowedChars.add(1042);
        } else if (seriesId == 1000603 || uName.contains("MIRA-CRA PARK")) {
            allowedChars = new HashSet<>();
            allowedChars.add(1023); allowedChars.add(1033); allowedChars.add(1043);
        }

        // Determine era lock for specific ticket banners (1039301, 1039302, 1049301) & Memory/Premium year banners
        int eraMinOrder = 0;
        int eraMaxOrder = Integer.MAX_VALUE;
        boolean onlySeasonLimitedUr = false;
        if (seriesId == 1039301) {
            eraMaxOrder = ORDER_104_START - 1;
        } else if (seriesId == 1039302) {
            eraMaxOrder = ORDER_104_START - 1;
            onlySeasonLimitedUr = true;
        } else if (seriesId == 1049301) {
            eraMinOrder = ORDER_104_START;
            eraMaxOrder = ORDER_105_START - 1;
        }

        // Determine which Season LimitedType(s) (1..4) this banner allows in its pool
        Set<Integer> allowedLimitedTypes = new HashSet<>();
        if (!onlySeasonLimitedUr) allowedLimitedTypes.add(0); // permanent pool
        if (isBirthday) {
            allowedLimitedTypes.add(9);
            allowedLimitedTypes.add(1);
            allowedLimitedTypes.add(2);
            allowedLimitedTypes.add(3);
            allowedLimitedTypes.add(4);
        }
        if (isParty || is25Anniv) allowedLimitedTypes.add(11);
        if (isGraduation || is25Anniv) allowedLimitedTypes.add(5);
        if (uName.contains("SPRING")) allowedLimitedTypes.add(1);
        if (uName.contains("SUMMER")) allowedLimitedTypes.add(2);
        if (uName.contains("AUTUMN")) allowedLimitedTypes.add(3);
        if (uName.contains("WINTER")) allowedLimitedTypes.add(4);
        if (onlySeasonLimitedUr || (isMemory && !uName.contains("SPRING") && !uName.contains("SUMMER") && !uName.contains("AUTUMN") && !uName.contains("WINTER")) || is25Anniv) {
            allowedLimitedTypes.add(1);
            allowedLimitedTypes.add(2);
            allowedLimitedTypes.add(3);
            allowedLimitedTypes.add(4);
        }
        // Any LimitedType explicitly present in this banner's PickUps/Exchange cards is also allowed
        Set<Integer> featuredIds = new LinkedHashSet<>();
        featuredIds.addAll(pickupCardIds);
        featuredIds.addAll(exchangeCardIds);
        for (int cid : featuredIds) {
            CardInfo ci = cardById.get(cid);
            if (ci != null) allowedLimitedTypes.add(ci.limitedType);
        }

        // Season year scope for MEMORY / PREMIUM banners (e.g. "2023 SPRING" -> 103rd era; "2024 SPRING" -> 104th era)
        int seasonLimitedMinOrd = 0;
        int seasonLimitedMaxOrd = Integer.MAX_VALUE;
        if (isMemory || isPremium) {
            if (uName.startsWith("2023-2024")) {
                seasonLimitedMaxOrd = ORDER_105_START - 1;
            } else if (uName.startsWith("2023 ")) {
                seasonLimitedMaxOrd = ORDER_104_START - 1;
            } else if (uName.startsWith("2024 ")) {
                seasonLimitedMinOrd = ORDER_104_START;
                seasonLimitedMaxOrd = ORDER_105_START - 1;
            } else if (uName.startsWith("2025 ")) {
                seasonLimitedMinOrd = ORDER_105_START;
            }
        }

        List<Integer> urPickups = new ArrayList<>();
        List<Integer> srPickups = new ArrayList<>();
        for (int cid : pickupCardIds) {
            CardInfo ci = cardById.get(cid);
            if (ci == null) continue;
            if (ci.isUrTier()) urPickups.add(cid);
            else if (ci.isSrTier()) srPickups.add(cid);
        }

        List<Integer> urRegular = new ArrayList<>();
        List<Integer> srRegular = new ArrayList<>();
        List<Integer> rRegular = new ArrayList<>();
        List<Integer> urSpecialFeatured = new ArrayList<>();

        for (CardInfo ci : allEligibleCards) {
            boolean isExplicitFeatured = featuredIds.contains(ci.cardId);

            // Strict special-rarity isolation:
            //   BR (9) only in BIRTHDAY; LR (7) only in LEGENDARY; mUR/mSR (95/94) only in DREAM INTERLUDE
            if (ci.rarity == 9 && !isBirthday) continue;
            if (ci.rarity == 7 && !isLegendary && !isExplicitFeatured) continue;
            if ((ci.rarity == 95 || ci.rarity == 94) && !isDreamInterlude && !isExplicitFeatured) continue;

            // Character filter (Birthday / Unit Welcome)
            if (allowedChars != null && !allowedChars.contains(ci.charId)) continue;

            // Era-locked ticket banner filter
            if (eraMinOrder > 0 || eraMaxOrder < Integer.MAX_VALUE) {
                // Allow 103rd/104th era cards; starter 103002xx Dream Believers belong to their char's era
                int effOrd = ci.orderId;
                if (effOrd < 10310000) {
                    if (ci.charId >= 1041 && ci.charId <= 1043) effOrd = ORDER_104_START;
                    else if (ci.charId >= 1051) effOrd = ORDER_105_START;
                }
                if (effOrd < eraMinOrder || effOrd > eraMaxOrder) continue;
                if (seriesId == 1039301 || seriesId == 1039302) {
                    if (ci.charId >= 1041) continue;
                } else if (seriesId == 1049301) {
                    if (ci.charId >= 1051) continue;
                }
            }

            // Chronological gate: never drop future cards from after this banner's StartTime!
            if (!isExplicitFeatured && ci.releaseTime > startTime) continue;

            // R cards: permanent only (unless explicitly featured)
            if (ci.isRTier()) {
                if (ci.limitedType == 0) rRegular.add(ci.cardId);
                continue;
            }

            // LimitedType gating for SR and UR
            if (!isExplicitFeatured) {
                if (ci.limitedType >= 200) continue; // Collab cards ONLY in their own banner!
                if (ci.limitedType == 9 && !isBirthday) continue;
                if (ci.limitedType == 11 && !(isParty || is25Anniv)) continue;
                if (ci.limitedType == 5 && !(isGraduation || is25Anniv)) continue;
                if (!allowedLimitedTypes.contains(ci.limitedType)) continue;
                // Regular VOL.x banners only include permanent off-banner cards (not other seasons' limiteds),
                // while MEMORY / PREMIUM / Season Limited ticket banners include that season+year's limiteds
                if (ci.limitedType >= 1 && ci.limitedType <= 4) {
                    if (isStandard) continue;
                    if (isBirthday) {
                        // Solo birthday banners include all past Season Limited cards of that birthday member
                    } else if (!isMemory && !isPremium && !onlySeasonLimitedUr && !is25Anniv) {
                        // In a normal VOL.x banner, allow same-season limited cards from the same school year up to startTime
                        long sameYearStart = startTime >= TICKS_2025_04_10 ? TICKS_2025_04_10
                            : (startTime >= TICKS_2024_04_13 ? TICKS_2024_04_13 : TICKS_2023_05_20);
                        if (ci.releaseTime < sameYearStart) continue;
                    } else if (isMemory || isPremium) {
                        if (ci.orderId < seasonLimitedMinOrd || ci.orderId > seasonLimitedMaxOrd) continue;
                    }
                }
                if (ci.isUrTier() && onlySeasonLimitedUr && ci.limitedType == 0) continue;
            }

            if (ci.isUrTier()) {
                urRegular.add(ci.cardId);
                if (isExplicitFeatured || (isParty && ci.limitedType == 11)
                    || ((isMemory || isPremium) && ci.limitedType >= 1 && ci.limitedType <= 4)) {
                    urSpecialFeatured.add(ci.cardId);
                }
            } else if (ci.isSrTier()) {
                srRegular.add(ci.cardId);
            }
        }

        // Guaranteed UR pool (slot #10 on PopId=301 / UR確定 banners):
        // Prefer banner's PickUp / Exchange / Party / Season-Limited URs; fallback to urRegular
        List<Integer> urGuaranteed = new ArrayList<>();
        if (isParty && paidPopId == 301) {
            // PARTY! PREMIUM: guaranteed PARTY! Limited UR
            for (int cid : urRegular) {
                CardInfo ci = cardById.get(cid);
                if (ci != null && ci.limitedType == 11) urGuaranteed.add(cid);
            }
        }
        if (urGuaranteed.isEmpty() && !urSpecialFeatured.isEmpty() && (isPremium || isMemory || isParty)) {
            urGuaranteed.addAll(urSpecialFeatured);
        }
        if (urGuaranteed.isEmpty()) urGuaranteed.addAll(urRegular);

        // Safe fallbacks so no pool can ever be empty even on edge banners
        if (urRegular.isEmpty()) {
            if (!urPickups.isEmpty()) urRegular.addAll(urPickups);
            else urRegular.add(10315010); // Dream Believers Kaho (launch UR, has movie & unit)
        }
        if (urGuaranteed.isEmpty()) urGuaranteed.addAll(urRegular);
        if (srRegular.isEmpty()) {
            if (!srPickups.isEmpty()) srRegular.addAll(srPickups);
            else if (allowedChars != null) {
                for (CardInfo ci : allEligibleCards) {
                    if (ci.isSrTier() && allowedChars.contains(ci.charId)) srRegular.add(ci.cardId);
                }
            } else {
                for (CardInfo ci : allEligibleCards) {
                    if (ci.isSrTier() && ci.limitedType == 0 && ci.releaseTime <= startTime) {
                        srRegular.add(ci.cardId);
                    }
                }
            }
            if (srRegular.isEmpty()) srRegular.add(10314010);
        }
        if (rRegular.isEmpty()) {
            for (CardInfo ci : allEligibleCards) {
                if (ci.isRTier() && ci.limitedType == 0
                    && (allowedChars == null || allowedChars.contains(ci.charId))
                    && ci.releaseTime <= startTime) {
                    rRegular.add(ci.cardId);
                }
            }
            if (rRegular.isEmpty() && allowedChars != null) {
                for (CardInfo ci : allEligibleCards) {
                    if (ci.isRTier() && allowedChars.contains(ci.charId)) rRegular.add(ci.cardId);
                }
            }
            if (rRegular.isEmpty()) rRegular.add(10313010);
        }

        return new BannerPool(
            seriesId, gachaType, isParty,
            singleTimes, consectiveTimes, paidTimes, ticketTimes,
            singlePopId, consectivePopId, paidPopId, ticketPopId,
            nameForcesUrGuarantee, noUrInNormalSlots,
            urPickups, srPickups, urRegular, srRegular, rRegular, urGuaranteed
        );
    }

    private JSONArray buildSeriesArray(int filterSeriesId) throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return arr;

        String filter = config.gachaFilter == null ? (config.gachaAllBanners ? "all" : "latest20") : config.gachaFilter;
        int pinId = config.gachaPinSeriesId;
        String orderDir = "oldest".equalsIgnoreCase(config.gachaSortOrder) ? "DESC" : "ASC";

        String whereClause = "";
        String limitClause = "";
        if (filterSeriesId > 0) {
            whereClause = "WHERE Id=" + filterSeriesId + " ";
        } else {
            String pinOr = pinId > 0 ? (" OR Id=" + pinId) : "";
            switch (filter.toLowerCase(Locale.US)) {
                case "latest20":
                    limitClause = " LIMIT 20";
                    break;
                case "105":
                    whereClause = "WHERE (Id >= 1050000" + pinOr + ") ";
                    break;
                case "104":
                    whereClause = "WHERE ((Id >= 1040000 AND Id < 1050000)" + pinOr + ") ";
                    break;
                case "103":
                    whereClause = "WHERE ((Id < 1040000)" + pinOr + ") ";
                    break;
                case "birthday":
                    whereClause = "WHERE (UPPER(GachaSeriesName) LIKE '%BIRTHDAY%'" + pinOr + ") ";
                    break;
                case "special":
                    whereClause = "WHERE (UPPER(GachaSeriesName) LIKE '%PARTY%' OR UPPER(GachaSeriesName) LIKE '%LEGENDARY%' OR UPPER(GachaSeriesName) LIKE '%ANNIVERSARY%' OR UPPER(GachaSeriesName) LIKE '%MEMORIAL%' OR UPPER(GachaSeriesName) LIKE '%DREAM%'" + pinOr + ") ";
                    break;
                default:
                    // "all": expose all 215 historical GachaSeries
                    break;
            }
        }

        // Order strictly by normalized OrderId (1=newest 2026/06 .. 215=oldest 2023/05), keeping pinned series guaranteed even under LIMIT 20
        String pinSort = pinId > 0 ? ("CASE WHEN Id=" + pinId + " THEN 0 ELSE 1 END, ") : "";
        String sql =
            "SELECT Id, GachaExchangePointId, PickUpCardSeriesId_1, PickUpCardSeriesId_2, " +
            "PickUpCardSeriesId_3, PickUpCardSeriesId_4, PickUpCardSeriesId_5, PickUpCardSeriesId_6 " +
            "FROM GachaSeries " +
            whereClause +
            "ORDER BY " + pinSort + "OrderId " + orderDir + ", Id DESC" + limitClause;
        try (Cursor c = mdb.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                int sid = c.getInt(0);
                int exPtId = c.getInt(1);
                JSONArray pickups = new JSONArray();
                for (int col = 2; col <= 7; col++) {
                    int psid = c.getInt(col);
                    if (psid > 0) {
                        Integer cid = seriesToBaseCardId.get(psid);
                        if (cid != null) pickups.put(cid.intValue());
                    }
                }
                int exPts = Integer.parseInt(store.getKv("gacha_pt_" + exPtId, "0"));
                int execCnt = Integer.parseInt(store.getKv("gacha_exec_" + sid, "0"));

                JSONObject g = new JSONObject();
                g.put("gacha_series_id", sid);
                g.put("user_exchange_point_num", exPts);
                g.put("user_series_exec_count", execCnt);
                g.put("received_gacha_prize_list", new JSONArray());
                g.put("user_single_ticket_num", 99);
                g.put("user_consective_ticket_num", 99);
                g.put("is_single_enable", true);
                g.put("is_consective_enable", true);
                g.put("is_paid_enable", true);
                g.put("single_campaign_id", 0);
                g.put("consective_campaign_id", 0);
                g.put("remaining_single_campaign_count", 0);
                g.put("remaining_consective_campaign_count", 0);
                g.put("remaining_limited_gacha_count", 999);
                g.put("remaining_limited_consective_gacha_count", 999);
                g.put("remaining_limited_paid_gacha_count", 999);
                g.put("card_list", pickups);
                g.put("time_limit_gacha_end_time", JSONObject.NULL);
                g.put("remaining_rotation_count", 0);
                arr.put(g);
            }
        }
        return arr;
    }

    private JSONObject handleGetSeriesList() throws Exception {
        JSONObject res = new JSONObject();
        res.put("gacha_series_list", buildSeriesArray(0));
        res.put("convert_exchange_point_list", new JSONArray());
        res.put("select_ticket_series_list", new JSONArray());
        res.put("expired_limited_gacha_ticket_id_confirm_list", new JSONArray());
        return res;
    }

    private int getExchangePointIdForSeries(int seriesId) {
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return seriesId;
        try (Cursor c = mdb.rawQuery("SELECT GachaExchangePointId FROM GachaSeries WHERE Id=?", new String[]{String.valueOf(seriesId)})) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return seriesId;
    }

    private JSONObject handleGetLotteryChance(JSONObject req) throws Exception {
        int seriesId = req.optInt("gacha_series_id", 0);
        BannerPool pool = getBannerPool(seriesId);

        int urTotalProb = pool.noUrInNormalSlots ? 0 : (pool.isParty ? 100000 : 50000);
        int srTotalProb = pool.noUrInNormalSlots ? 200000 : 150000;
        int rTotalProb = 1000000 - urTotalProb - srTotalProb;

        JSONArray rarities = new JSONArray();
        if (urTotalProb > 0) rarities.put(M1ApiHandler.obj("rarity", "UR", "prob", urTotalProb));
        rarities.put(M1ApiHandler.obj("rarity", "SR", "prob", srTotalProb));
        rarities.put(M1ApiHandler.obj("rarity", "R", "prob", rTotalProb));

        JSONArray cards = new JSONArray();
        int order = 1;
        Set<Integer> added = new HashSet<>();

        // PickUp URs
        if (urTotalProb > 0) {
            int puBudget = pool.urPickups.isEmpty() ? 0 : (pool.urRegular.size() <= pool.urPickups.size() ? urTotalProb : (urTotalProb * 2) / 5);
            int puEach = pool.urPickups.isEmpty() ? 0 : Math.max(1, puBudget / pool.urPickups.size());
            for (int cid : pool.urPickups) {
                cards.put(M1ApiHandler.obj(
                    "card_datas_id", cid,
                    "card_rarity", cardRarityStr.getOrDefault(cid, "UR"),
                    "card_name", cardNames.getOrDefault(cid, "PickUp"),
                    "prob", puEach,
                    "order_id", order++
                ));
                added.add(cid);
            }
            int remUr = 0;
            for (int cid : pool.urRegular) if (!added.contains(cid)) remUr++;
            if (remUr > 0) {
                int urEach = Math.max(1, (urTotalProb - puBudget) / remUr);
                for (int cid : pool.urRegular) {
                    if (added.contains(cid)) continue;
                    cards.put(M1ApiHandler.obj(
                        "card_datas_id", cid,
                        "card_rarity", cardRarityStr.getOrDefault(cid, "UR"),
                        "card_name", cardNames.getOrDefault(cid, ""),
                        "prob", urEach,
                        "order_id", order++
                    ));
                    added.add(cid);
                }
            }
        }

        // SR pool
        int srEach = pool.srRegular.isEmpty() ? 0 : Math.max(1, srTotalProb / pool.srRegular.size());
        for (int cid : pool.srRegular) {
            if (added.contains(cid)) continue;
            cards.put(M1ApiHandler.obj(
                "card_datas_id", cid,
                "card_rarity", cardRarityStr.getOrDefault(cid, "SR"),
                "card_name", cardNames.getOrDefault(cid, ""),
                "prob", srEach,
                "order_id", order++
            ));
            added.add(cid);
        }

        // R pool
        int rEach = pool.rRegular.isEmpty() ? 0 : Math.max(1, rTotalProb / pool.rRegular.size());
        for (int cid : pool.rRegular) {
            if (added.contains(cid)) continue;
            cards.put(M1ApiHandler.obj(
                "card_datas_id", cid,
                "card_rarity", cardRarityStr.getOrDefault(cid, "R"),
                "card_name", cardNames.getOrDefault(cid, ""),
                "prob", rEach,
                "order_id", order++
            ));
            added.add(cid);
        }

        JSONArray probList = new JSONArray();
        probList.put(M1ApiHandler.obj("title", "通常枠", "gacha_prob_rarity_list", rarities, "gacha_prob_card_list", cards));

        // Add 10th-slot UR Guaranteed table when banner has PopId=301 or UR確定
        if (pool.paidPopId == 301 || pool.nameForcesUrGuarantee) {
            JSONArray gRar = new JSONArray();
            gRar.put(M1ApiHandler.obj("rarity", "UR", "prob", 1000000));
            JSONArray gCards = new JSONArray();
            int gOrder = 1;
            int gEach = pool.urGuaranteedPool.isEmpty() ? 1000000 : Math.max(1, 1000000 / pool.urGuaranteedPool.size());
            for (int cid : pool.urGuaranteedPool) {
                gCards.put(M1ApiHandler.obj(
                    "card_datas_id", cid,
                    "card_rarity", cardRarityStr.getOrDefault(cid, "UR"),
                    "card_name", cardNames.getOrDefault(cid, ""),
                    "prob", gEach,
                    "order_id", gOrder++
                ));
            }
            probList.put(M1ApiHandler.obj("title", "10枠目（UR確定）", "gacha_prob_rarity_list", gRar, "gacha_prob_card_list", gCards));
        }

        return M1ApiHandler.obj("gacha_prob_list", probList, "gacha_bonus_prob_list", new JSONArray());
    }

    private JSONObject handleSetPurchase(JSONObject req) throws Exception {
        int seriesId = req.optInt("gacha_series_id", 1055003);
        int purchaseType = req.optInt("gacha_set_purchase_type", 2);
        // 1=Single, 2=Consective, 3=PaidSiscaOnly (1 or 10 depending on GiftlessGachas), 4=SingleTicket, 5=ConsectiveTicket
        BannerPool pool = getBannerPool(seriesId);
        int count = pool.getPullCount(purchaseType);
        boolean guaranteedUr = pool.isGuaranteedUr(purchaseType, count);
        boolean guaranteedSrPlus = pool.isGuaranteedSrPlus(purchaseType, count);

        int exPtId = getExchangePointIdForSeries(seriesId);
        long ptBefore = Long.parseLong(store.getKv("gacha_pt_" + exPtId, "0"));
        long ptAfter = (exPtId > 0) ? (ptBefore + count) : ptBefore;
        if (exPtId > 0) store.setKv("gacha_pt_" + exPtId, String.valueOf(ptAfter));

        int execCnt = Integer.parseInt(store.getKv("gacha_exec_" + seriesId, "0")) + count;
        store.setKv("gacha_exec_" + seriesId, String.valueOf(execCnt));

        // Track previously drawn card IDs so first pull shows "NEW" in gacha animation!
        Set<Integer> drawnBefore = new HashSet<>();
        try (Cursor c = store.save().rawQuery("SELECT DISTINCT card_datas_id FROM gacha_history", null)) {
            while (c.moveToNext()) drawnBefore.add(c.getInt(0));
        }

        JSONArray results = new JSONArray();
        SQLiteDatabase sdb = store.save();
        for (int i = 0; i < count; i++) {
            boolean isLastSlot = (i == count - 1);
            int cardId = drawOne(pool, isLastSlot && guaranteedUr, isLastSlot && guaranteedSrPlus);
            boolean isNew = !drawnBefore.contains(cardId);
            drawnBefore.add(cardId);

            JSONObject r = new JSONObject();
            r.put("order_id", i + 1);
            r.put("card_datas_id", cardId);
            r.put("is_new", isNew);
            r.put("coin_num", isNew ? 0L : 10L);
            r.put("material_limitbreak_item_id", 0);
            r.put("material_limitbreak_num", 0);
            results.put(r);

            synchronized (store) {
                sdb.execSQL(
                    "INSERT INTO gacha_history(gacha_series_id, card_datas_id, created_at) VALUES(?, ?, ?)",
                    new Object[]{seriesId, cardId, config.getEffectiveServerDateIso()}
                );
            }
        }

        JSONObject gp = new JSONObject();
        gp.put("exchange_point_id", exPtId);
        gp.put("user_guarantee_point_num_before", ptBefore);
        gp.put("user_guarantee_point_num_after", ptAfter);

        JSONObject res = new JSONObject();
        res.put("gacha_result_list", results);
        res.put("gacha_guarantee_point", gp);
        res.put("gacha_bonus_result_list", new JSONArray());
        res.put("user_single_ticket_num", 99);
        res.put("user_consective_ticket_num", 99);
        res.put("gacha_campaign_info_list", new JSONArray());
        res.put("gacha_series_list", buildSeriesArray(0));
        return res;
    }

    private int drawOne(BannerPool pool, boolean guaranteedUr, boolean guaranteedSrPlus) {
        if (guaranteedUr) {
            if (!pool.urPickups.isEmpty() && rng.nextInt(100) < 50 && pool.urGuaranteedPool.size() > pool.urPickups.size()) {
                return pool.urPickups.get(rng.nextInt(pool.urPickups.size()));
            }
            return pool.urGuaranteedPool.get(rng.nextInt(pool.urGuaranteedPool.size()));
        }

        int roll = rng.nextInt(1000);
        // Official LinkLike rates: 5% UR (10% on PARTY! Fes), 15% SR, 80% R (75% on PARTY!)
        int urCut = pool.noUrInNormalSlots ? 0 : (pool.isParty ? 100 : 50);
        int srCut = urCut + (pool.noUrInNormalSlots ? 200 : 150);

        if (roll < urCut && !pool.urRegular.isEmpty()) {
            if (!pool.urPickups.isEmpty() && rng.nextInt(100) < 40) {
                return pool.urPickups.get(rng.nextInt(pool.urPickups.size()));
            }
            return pool.urRegular.get(rng.nextInt(pool.urRegular.size()));
        }
        if ((roll < srCut || guaranteedSrPlus) && !pool.srRegular.isEmpty()) {
            if (!pool.srPickups.isEmpty() && rng.nextInt(100) < 35) {
                return pool.srPickups.get(rng.nextInt(pool.srPickups.size()));
            }
            return pool.srRegular.get(rng.nextInt(pool.srRegular.size()));
        }
        if (!pool.rRegular.isEmpty()) {
            return pool.rRegular.get(rng.nextInt(pool.rRegular.size()));
        }
        return pool.urRegular.get(0);
    }

    private JSONObject handleGetHistory() throws Exception {
        JSONArray histList = new JSONArray();
        List<int[]> rows = new ArrayList<>();
        try (Cursor c = store.save().rawQuery(
            "SELECT gacha_series_id, card_datas_id FROM gacha_history ORDER BY id DESC LIMIT 100", null)) {
            while (c.moveToNext()) rows.add(new int[]{c.getInt(0), c.getInt(1)});
        }
        int i = 0;
        while (i < rows.size()) {
            int sid = rows.get(i)[0];
            JSONArray infos = new JSONArray();
            int ord = 1;
            while (i < rows.size() && rows.get(i)[0] == sid && ord <= 10) {
                JSONObject inf = new JSONObject();
                inf.put("order_id", (long) ord++);
                inf.put("card_datas_id", rows.get(i)[1]);
                inf.put("gacha_bonus_result_history_list", new JSONArray());
                infos.put(inf);
                i++;
            }
            JSONObject h = new JSONObject();
            h.put("gacha_series_id", sid);
            h.put("gacha_date_time", config.getEffectiveServerDateIso());
            h.put("gacha_price_type", 2);
            h.put("gacha_price_num", infos.length() >= 10 ? 2000L : 200L);
            h.put("gacha_result_history_info_list", infos);
            histList.put(h);
        }
        return M1ApiHandler.obj("gacha_result_history_list", histList);
    }

    private JSONObject handleGetGuaranteePointList(JSONObject req) throws Exception {
        int exPtId = req.optInt("exchange_point_id", 0);
        int seriesId = req.optInt("gacha_series_id", 0);
        JSONArray items = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            String sql = exPtId > 0
                ? "SELECT Id FROM ExchangePointRate WHERE ExchangePointId=? ORDER BY Id"
                : "SELECT Id FROM ExchangePointRate WHERE GachaSeriesId=? ORDER BY Id";
            int key = exPtId > 0 ? exPtId : seriesId;
            try (Cursor c = mdb.rawQuery(sql, new String[]{String.valueOf(key)})) {
                while (c.moveToNext()) {
                    items.put(M1ApiHandler.obj(
                        "exchange_point_rate_id", c.getInt(0),
                        "remaining_exchange_num", 99,
                        "is_having", true
                    ));
                }
            }
        }
        return M1ApiHandler.obj("exchange_item_list", items);
    }

    private JSONObject handleSetGuaranteePointExchange(JSONObject req) throws Exception {
        int rateId = req.optInt("exchange_point_rate_id", 0);
        JSONArray receipts = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null && rateId > 0) {
            try (Cursor c = mdb.rawQuery(
                "SELECT ExchangePointId, ExchangeItemType, ExchangeItemId, ExchangeItemQuantity, ExchangePrice FROM ExchangePointRate WHERE Id=?",
                new String[]{String.valueOf(rateId)})) {
                if (c.moveToFirst()) {
                    int exPtId = c.getInt(0);
                    int price = c.getInt(4);
                    long cur = Long.parseLong(store.getKv("gacha_pt_" + exPtId, "0"));
                    store.setKv("gacha_pt_" + exPtId, String.valueOf(Math.max(0L, cur - price)));
                    receipts.put(M1ApiHandler.obj(
                        "get_item_type", c.getInt(1),
                        "get_id", c.getInt(2),
                        "get_num", c.getLong(3),
                        "is_new", false
                    ));
                }
            }
        }
        return M1ApiHandler.obj("receipt_items", receipts);
    }

    private JSONObject handleGetExchangeCardList(JSONObject req) throws Exception {
        int exId = req.optInt("exchange_id", 0);
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT ExchangeItemId FROM ExchangePointRate WHERE ExchangePointId=? AND ExchangeItemType=2 ORDER BY Id",
                new String[]{String.valueOf(exId)})) {
                while (c.moveToNext()) {
                    int cid = c.getInt(0);
                    list.put(M1ApiHandler.obj(
                        "card_datas_id", cid,
                        "card_rarity", cardRarityStr.getOrDefault(cid, "UR"),
                        "card_name", cardNames.getOrDefault(cid, ""),
                        "is_having", true
                    ));
                }
            }
        }
        return M1ApiHandler.obj("exchange_card_list", list);
    }

    private JSONObject handleSetPrizeReceive(JSONObject req) throws Exception {
        return M1ApiHandler.obj("result", true);
    }

    private JSONObject handleWebviewGachaDetail(JSONObject req) throws Exception {
        int seriesId = req.optInt("gacha_series_id", 0);
        BannerPool pool = getBannerPool(seriesId);
        JSONArray pickups = new JSONArray();
        for (int cid : pool.urPickups) {
            pickups.put(M1ApiHandler.obj(
                "card_datas_id", cid,
                "card_name", cardNames.getOrDefault(cid, ""),
                "rarity", cardRarityStr.getOrDefault(cid, "UR"),
                "rate", pool.isParty ? "2.000%" : "1.000%"
            ));
        }
        return M1ApiHandler.obj(
            "gacha_series_id", seriesId,
            "ur_rate", pool.isParty ? "10.000%" : "5.000%",
            "sr_rate", "15.000%",
            "r_rate", pool.isParty ? "75.000%" : "80.000%",
            "pickup_list", pickups
        );
    }
}

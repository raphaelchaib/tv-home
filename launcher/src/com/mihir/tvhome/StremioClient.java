package com.mihir.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Public Stremio catalogs (Cinemeta), no account needed.
 *
 * Stremio's own API needs an auth key from the account; the addon catalogs below are the public
 * half of the same data, which is enough for a "what is popular" row. A logged-in integration
 * (library, progress) would be a separate step with the owner's key.
 *
 * Catalog ids: "movie/top", "series/top", "movie/year", "series/year", "movie/imdbRating"...
 */
final class StremioClient {

    static final class Item {
        String id;
        String type = "movie";
        String name = "";
        String sub = "";
        String poster;
    }

    private StremioClient() { }

    static String url(String catalog) {
        return "https://cinemeta-catalogs.strem.io/top/catalog/" + catalog + ".json";
    }

    /** "movie/top" -> "movie"; used for the deep link and the row title. */
    static String type(String catalog) {
        int slash = catalog.indexOf('/');
        return slash <= 0 ? "movie" : catalog.substring(0, slash);
    }

    static String posterUrl(String imdbId) {
        return "https://images.metahub.space/poster/small/" + imdbId + "/img";
    }

    static List<Item> parse(String json, String catalog) {
        List<Item> out = new ArrayList<>();
        try {
            JSONArray metas = new JSONObject(json).optJSONArray("metas");
            if (metas == null) return out;
            for (int i = 0; i < metas.length() && out.size() < 14; i++) {
                JSONObject o = metas.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.id = o.optString("imdb_id", o.optString("id", ""));
                if (it.id.isEmpty()) continue;
                it.type = o.optString("type", type(catalog));
                it.name = o.optString("name", "");
                if (it.name.isEmpty()) continue;
                it.sub = o.optString("releaseInfo", o.optString("imdbRating", ""));
                it.poster = o.optString("poster", posterUrl(it.id));
                if (it.poster == null || it.poster.isEmpty()) it.poster = posterUrl(it.id);
                out.add(it);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Deep link Stremio understands; the launcher falls back to opening the app. */
    static String detailUri(Item it) {
        return "stremio://detail/" + it.type + "/" + it.id;
    }
}

package com.facelapse.app;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;

final class BatchShotAdvice {
    private static final int HISTORY_LIMIT = 20;
    private static final int STARTING_SUGGESTION = 4;
    private static final int MIN_SUGGESTION = 2;
    private static final int MAX_SUGGESTION = 24;

    static int suggest(String saved) {
        JSONArray history = read(saved);
        var picks = new ArrayList<Integer>(history.length());
        for (int i = 0; i < history.length(); i++) {
            int shot = history.optInt(i, 0);
            if (shot > 0) picks.add(shot);
        }
        if (picks.size() < 3) return STARTING_SUGGESTION;

        picks.sort(Integer::compareTo);
        // Select the smallest count that includes four out of five recent saved picks.
        int index = (int) Math.ceil(picks.size() * 0.8) - 1;
        return Math.max(MIN_SUGGESTION, Math.min(MAX_SUGGESTION, picks.get(index)));
    }

    static String record(String saved, int shot) {
        JSONArray history = read(saved);
        if (shot > 0) history.put(shot);
        while (history.length() > HISTORY_LIMIT) history.remove(0);
        return history.toString();
    }

    private static JSONArray read(String saved) {
        try {
            return new JSONArray(saved);
        } catch (JSONException invalid) {
            return new JSONArray();
        }
    }

    private BatchShotAdvice() {}
}

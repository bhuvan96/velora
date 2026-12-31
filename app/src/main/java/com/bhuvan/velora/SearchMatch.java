package com.bhuvan.velora;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Phonetic and typo-tolerant query matcher adapted from TV Town's SearchMatch for Velora.
 * Forgives common Hinglish/Indic transliteration variations ("zindagi"/"jindagi", "pyaar"/"pyar",
 * "zee"/"jee"), punctuation differences, spaceless queries ("indino" -> "In Dino"), and 1-char
 * typos on words of 4+ sound characters.
 */
final class SearchMatch {

    static final int NONE = Integer.MAX_VALUE;

    private SearchMatch() {}

    /** Lower case, accents stripped, punctuation converted to single spaces. */
    static String plain(String s) {
        if (s == null) return "";
        String d = Normalizer.normalize(s, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
        return d.replaceAll("[^\\p{L}\\p{N} ]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** Normalizes equivalent consonant/vowel spellings for phonetic matching. */
    static String sound(String word) {
        if (word == null || word.isEmpty()) return "";
        String w = word;
        w = w.replace("chh", "c").replace("ch", "c").replace("sh", "s").replace("ph", "f");
        w = w.replace("bh", "b").replace("dh", "d").replace("gh", "g").replace("kh", "k").replace("th", "t");
        w = w.replace('w', 'v').replace('z', 'j').replace('q', 'k');
        w = w.replace("ee", "i").replace("oo", "u").replace("ou", "u").replace("ai", "e").replace("ay", "e");
        w = w.replace('y', 'i');
        StringBuilder b = new StringBuilder(w.length());
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (i == 0 || c != w.charAt(i - 1)) b.append(c);
        }
        return b.toString();
    }

    static String[] words(String plain) {
        return plain == null || plain.isEmpty() ? new String[0] : plain.split(" ");
    }

    static String[] sounds(String[] words) {
        if (words == null || words.length == 0) return new String[0];
        String[] out = new String[words.length];
        for (int i = 0; i < words.length; i++) out[i] = sound(words[i]);
        return out;
    }

    /** True when at most one insertion, deletion, or substitution separates a and b. */
    private static boolean withinOne(String a, String b) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > 1) return false;
        int i = 0, j = 0;
        boolean used = false;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) {
                i++;
                j++;
                continue;
            }
            if (used) return false;
            used = true;
            if (la > lb) i++;
            else if (lb > la) j++;
            else {
                i++;
                j++;
            }
        }
        return !used || (i == la && j == lb);
    }

    /** One typed word against one name word: 0 exact prefix, 1 sound prefix, 2 1-edit off, else NONE. */
    private static int matchWord(String typed, String typedSound, String name, String nameSound) {
        if (name.startsWith(typed)) return 0;
        if (!typedSound.isEmpty() && nameSound.startsWith(typedSound)) return 1;
        int n = typedSound.length();
        if (n < 5) return NONE;
        for (int len = n - 1; len <= n + 1; len++) {
            if (len >= 4 && len <= nameSound.length() && withinOne(typedSound, nameSound.substring(0, len))) {
                return 2;
            }
        }
        return NONE;
    }

    /** Scores how well typed words fit a title (lower is better), or {@link #NONE}. */
    static int score(String typedPlain, String[] typedWords, String[] typedSounds,
                     String namePlain, String[] nameWords, String[] nameSounds) {
        if (typedWords == null || typedWords.length == 0 || nameWords == null || nameWords.length == 0) {
            return NONE;
        }
        int worst = 0;
        for (int i = 0; i < typedWords.length; i++) {
            int best = NONE;
            for (int j = 0; j < nameWords.length && best > 0; j++) {
                best = Math.min(best, matchWord(typedWords[i], typedSounds[i], nameWords[j], nameSounds[j]));
            }
            if (best == NONE) {
                if (typedWords.length == 1) {
                    String noSpace = namePlain.replace(" ", "");
                    if (typedWords[0].length() >= 3 && noSpace.startsWith(typedWords[0])) return 150;
                    if (typedWords[0].length() >= 4 && noSpace.contains(typedWords[0])) return 220;
                }
                return NONE;
            }
            worst = Math.max(worst, best);
        }
        int s = worst * 100;
        if (namePlain.equals(typedPlain)) s -= 60;
        else if (namePlain.startsWith(typedPlain)) s -= 40;
        else if (nameWords[0].startsWith(typedWords[0])) s -= 20;
        return s;
    }

    /** Scores secondary metadata (e.g., Live TV EPG title/language/category), ranked below direct title matches. */
    static int scoreSecondary(String typedPlain, String[] typedWords, String[] typedSounds,
                              String secPlain, String[] secWords, String[] secSounds) {
        if (secPlain == null || secPlain.isEmpty() || secWords == null || secWords.length == 0) {
            return NONE;
        }
        int s = score(typedPlain, typedWords, typedSounds, secPlain, secWords, secSounds);
        return s == NONE ? NONE : s + 180;
    }
}

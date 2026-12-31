package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SearchMatchTest {
    @Test
    public void plainNormalizesDiacriticsAndPunctuation() {
        assertEquals("", SearchMatch.plain(null));
        assertEquals("cafe de la mer", SearchMatch.plain("  Café,  de-la\tMer! "));
        assertEquals("in dino 2", SearchMatch.plain("In: Dino — 2"));
    }

    @Test
    public void soundCollapsesIndicTransliterations() {
        assertEquals(SearchMatch.sound("zindagi"), SearchMatch.sound("jindagi"));
        assertEquals(SearchMatch.sound("pyaar"), SearchMatch.sound("pyar"));
        assertEquals(SearchMatch.sound("zee"), SearchMatch.sound("jee"));
        assertEquals(SearchMatch.sound("bharat"), SearchMatch.sound("barat"));
        assertArrayEquals(new String[]{"jindagi", "na"}, SearchMatch.sounds(new String[]{"zindagi", "na"}));
    }

    @Test
    public void scoreRanksExactOverPhoneticOverTypoAndRejectsMismatch() {
        String title = SearchMatch.plain("Zindagi Na Milegi Dobara");
        String[] tw = SearchMatch.words(title);
        String[] ts = SearchMatch.sounds(tw);

        String qExact = SearchMatch.plain("zindagi");
        int exact = SearchMatch.score(qExact, SearchMatch.words(qExact), SearchMatch.sounds(SearchMatch.words(qExact)), title, tw, ts);

        String qSound = SearchMatch.plain("jindagi");
        int phonetic = SearchMatch.score(qSound, SearchMatch.words(qSound), SearchMatch.sounds(SearchMatch.words(qSound)), title, tw, ts);

        String qTypo = SearchMatch.plain("zindagx");
        int typo = SearchMatch.score(qTypo, SearchMatch.words(qTypo), SearchMatch.sounds(SearchMatch.words(qTypo)), title, tw, ts);

        String qMiss = SearchMatch.plain("inception");
        int miss = SearchMatch.score(qMiss, SearchMatch.words(qMiss), SearchMatch.sounds(SearchMatch.words(qMiss)), title, tw, ts);

        assertTrue("exact < phonetic: " + exact + " vs " + phonetic, exact < phonetic);
        assertTrue("phonetic < typo: " + phonetic + " vs " + typo, phonetic < typo);
        assertEquals(SearchMatch.NONE, miss);
    }

    @Test
    public void scoreHandlesSpacelessAndSecondaryMetadata() {
        String title = SearchMatch.plain("In Dino");
        String[] tw = SearchMatch.words(title);
        String[] ts = SearchMatch.sounds(tw);

        String q = SearchMatch.plain("indino");
        int spaceless = SearchMatch.score(q, SearchMatch.words(q), SearchMatch.sounds(SearchMatch.words(q)), title, tw, ts);
        assertEquals(150, spaceless);

        int sec = SearchMatch.scoreSecondary(q, SearchMatch.words(q), SearchMatch.sounds(SearchMatch.words(q)), title, tw, ts);
        assertEquals(spaceless + 180, sec);
        assertEquals(SearchMatch.NONE, SearchMatch.scoreSecondary(q, SearchMatch.words(q), SearchMatch.sounds(SearchMatch.words(q)), "", new String[0], new String[0]));
    }
}

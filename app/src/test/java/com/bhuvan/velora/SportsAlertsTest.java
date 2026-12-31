package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SportsAlertsTest {
    @Test
    public void parseScoreHandlesCricketAndFootballFormats() {
        SportsAlerts.ParsedScore c1 = SportsAlerts.parseScore("142/4 (16.3)", false);
        assertEquals(1, c1.innings);
        assertEquals(142, c1.runs);
        assertEquals(4, c1.wkts);
        assertEquals(16.3, c1.overs, 0.001);

        SportsAlerts.ParsedScore cAllOut = SportsAlerts.parseScore("180 (19.4)", false);
        assertEquals(180, cAllOut.runs);
        assertEquals(10, cAllOut.wkts);

        SportsAlerts.ParsedScore cTest = SportsAlerts.parseScore("320 & 84/2 (21.0)", false);
        assertEquals(2, cTest.innings);
        assertEquals(84, cTest.runs);
        assertEquals(2, cTest.wkts);

        SportsAlerts.ParsedScore fb = SportsAlerts.parseScore("2", true);
        assertEquals(2, fb.runs);
        assertEquals(0, fb.wkts);
    }

    @Test
    public void crunchAndCloseDetection() {
        Cricket.Match t20 = new Cricket.Match();
        t20.status = "India need 24 runs in 12 balls";
        assertTrue(SportsAlerts.isCricketCrunch(t20,
                SportsAlerts.parseScore("180/4 (20)", false),
                SportsAlerts.parseScore("157/5 (18.0)", false)));

        t20.status = "1st Innings";
        assertFalse(SportsAlerts.isCricketCrunch(t20,
                SportsAlerts.parseScore("60/1 (8.0)", false),
                SportsAlerts.parseScore("", false)));

        Cricket.Match superOver = new Cricket.Match();
        superOver.status = "Match tied - Super Over";
        assertTrue(SportsAlerts.isCricketCrunch(superOver,
                SportsAlerts.parseScore("180/6 (20)", false),
                SportsAlerts.parseScore("180/8 (20)", false)));

        Cricket.Match nba = new Cricket.Match();
        nba.league = "NBA";
        nba.status = "4th Quarter 1:12";
        assertTrue(SportsAlerts.isAmericanClose(nba, 102, 106));
        assertFalse(SportsAlerts.isAmericanClose(nba, 90, 106));
        nba.status = "2nd Quarter 4:00";
        assertFalse(SportsAlerts.isAmericanClose(nba, 50, 50));
    }
}

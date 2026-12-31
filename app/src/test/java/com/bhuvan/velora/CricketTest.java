package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CricketTest {
    @Test
    public void teamPriorityOrdersFullMembersAndExcludesYouthOrAssociates() {
        assertEquals(0, Cricket.teamPriority("India"));
        assertEquals(1, Cricket.teamPriority("Australia Women"));
        assertEquals(2, Cricket.teamPriority("England"));
        assertEquals(11, Cricket.teamPriority("Zimbabwe"));
        assertEquals(-1, Cricket.teamPriority("India A"));
        assertEquals(-1, Cricket.teamPriority("Australia Under-19"));
        assertEquals(-1, Cricket.teamPriority("England Lions"));
        assertEquals(-1, Cricket.teamPriority("Nepal"));
        assertEquals(-1, Cricket.teamPriority(""));
        assertEquals(-1, Cricket.teamPriority(null));
    }

    @Test
    public void leaguePriorityAllowsOnlyApprovedFranchiseLeagues() {
        assertEquals(0, Cricket.leaguePriority("Indian Premier League"));
        assertEquals(0, Cricket.leaguePriority("WPL 2026"));
        assertEquals(1, Cricket.leaguePriority("Big Bash League"));
        assertEquals(1, Cricket.leaguePriority("WBBL"));
        assertEquals(-1, Cricket.leaguePriority("Ranji Trophy"));
        assertEquals(-1, Cricket.leaguePriority("Sheffield Shield"));
        assertEquals(-1, Cricket.leaguePriority(null));
    }

    @Test
    public void isWomenMatchDetectsAllMarkers() {
        assertTrue(Cricket.isWomenMatch(9, "", "", "", "", "", ""));
        assertTrue(Cricket.isWomenMatch(1, "Women's ODI", "", "", "", "", ""));
        assertTrue(Cricket.isWomenMatch(0, "", "WPL 2026", "", "", "", ""));
        assertTrue(Cricket.isWomenMatch(1, "", "", "India Women", "Australia", "IND", "AUS"));
        assertTrue(Cricket.isWomenMatch(1, "", "", "India", "England", "IND-W", "ENG-W"));
        assertFalse(Cricket.isWomenMatch(1, "Test", "Border-Gavaskar Trophy", "India", "Australia", "IND", "AUS"));
    }
}

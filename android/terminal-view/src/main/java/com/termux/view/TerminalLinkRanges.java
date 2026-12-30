package com.termux.view;

import com.termux.terminal.TerminalEmulator;

/** PocketShell: the cells to paint as web addresses. Drawing only, the terminal's contents are not changed. */
public interface TerminalLinkRanges {
    /** For each row shown from {@code topRow}: start, end (exclusive) column pairs, or null; null when there are none. */
    int[][] of(TerminalEmulator emulator, int topRow);
}

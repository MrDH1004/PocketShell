package com.termux.view;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.termux.terminal.RemoteTerminalSession;

/**
 * The interface for communication between {@link TerminalView} and its client. It allows for getting
 * various  configuration options from the client and for sending back data to the client like logs,
 * key events, both hardware and IME (which makes it different from that available with
 * {@link View#setOnKeyListener(View.OnKeyListener)}, etc. It must be set for the
 * {@link TerminalView} through {@link TerminalView#setTerminalViewClient(TerminalViewClient)}.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     */
    float onScale(float scale);



    /**
     * On a single tap on the terminal if terminal mouse reporting not enabled.
     */
    void onSingleTapUp(MotionEvent e);

    /**
     * PocketShell: a tap the client handles itself, asked before it is reported as a mouse click or reaches
     * {@link #onSingleTapUp}. Return true when consumed.
     */
    default boolean onTapHandled(MotionEvent e) {
        return false;
    }

    /**
     * PocketShell: finger/wheel scroll of {@code rowsDown} rows (negative = towards older lines). Return true when the
     * client scrolled its own content, so the emulator transcript is not scrolled.
     */
    default boolean onRemoteScroll(int rowsDown) {
        return false;
    }

    /** PocketShell: whether {@link #onRemoteScroll} can move {@code rowsDown} (sign only) further, for edge effects. */
    default boolean canRemoteScroll(int rowsDown) {
        return false;
    }

    /**
     * PocketShell: a finger that went down on screen cell ({@code column}, {@code row}) starts to scroll, towards newer
     * lines or not. Return true to get the whole gesture as {@link #onScrollTaken} instead of any other scrolling.
     */
    default boolean onScrollStart(int column, int row, boolean newer) {
        return false;
    }

    /** PocketShell: {@code rowsDown} rows of a gesture (or its fling) the client took in {@link #onScrollStart}. */
    default void onScrollTaken(int rowsDown) {
    }

    /** PocketShell: what 복사 puts on the clipboard for the selected cells, which read {@code text}. */
    default String onCopySelection(int x1, int y1, int x2, int y2, String text) {
        return text;
    }

    /** PocketShell: the keyboard put in {@code text} with line breaks at once (its clipboard). Return true to take it over. */
    default boolean onLinesCommitted(String text) {
        return false;
    }

    boolean shouldBackButtonBeMappedToEscape();

    boolean shouldEnforceCharBasedInput();

    boolean shouldUseCtrlSpaceWorkaround();

    boolean isTerminalViewSelected();



    void copyModeChanged(boolean copyMode);



    boolean onKeyDown(int keyCode, KeyEvent e, RemoteTerminalSession session);

    boolean onKeyUp(int keyCode, KeyEvent e);

    boolean onLongPress(MotionEvent event);



    boolean readControlKey();

    boolean readAltKey();

    boolean readShiftKey();

    boolean readFnKey();



    boolean onCodePoint(int codePoint, boolean ctrlDown, RemoteTerminalSession session);


    void onEmulatorSet();


    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}

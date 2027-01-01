package com.neststudio.pocketshell.core

/**
 * What the file viewer shows: the file rendered (markdown only), its text, or the editor. The pencil goes to the
 * editor; there the eye, and the system Back, return to the view. Leaving the screen with unsaved edits asks first,
 * from whichever of the three.
 */
class ViewerMode(val markdown: Boolean, start: Mode = if (markdown) Mode.RENDERED else Mode.TEXT) {
    enum class Mode { RENDERED, TEXT, EDIT }
    enum class Back { VIEW, ASK, CLOSE }
    enum class Button { EDIT, VIEW, SAVE, SOURCE, RENDERED }

    var mode: Mode = if (start == Mode.RENDERED && !markdown) Mode.TEXT else start
        private set

    fun edit() { mode = Mode.EDIT }

    /** Out of the editor, to the rendered page (a file without one: its text). */
    fun view() { mode = if (markdown) Mode.RENDERED else Mode.TEXT }

    /** `</>`: the text of a markdown file and back. */
    fun toggleSource() { if (markdown && mode != Mode.EDIT) mode = if (mode == Mode.TEXT) Mode.RENDERED else Mode.TEXT }

    /** What Back does now; [Back.VIEW] has already switched. */
    fun back(dirty: Boolean): Back = when {
        mode == Mode.EDIT -> { view(); Back.VIEW }
        dirty -> Back.ASK
        else -> Back.CLOSE
    }

    /** The toolbar's buttons for this mode. */
    fun buttons(canEdit: Boolean): List<Button> = when (mode) {
        Mode.EDIT -> listOf(Button.VIEW, Button.SAVE)
        else -> listOfNotNull(
            Button.EDIT.takeIf { canEdit },
            (if (mode == Mode.TEXT) Button.RENDERED else Button.SOURCE).takeIf { markdown },
        )
    }

    /** The "not saved" bar: a view showing edits the PC does not have. */
    fun unsavedBar(dirty: Boolean): Boolean = dirty && mode != Mode.EDIT
}

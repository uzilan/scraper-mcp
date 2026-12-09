package scraper.tui

import com.googlecode.lanterna.gui2.TextGUI
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/** Posts coroutine continuations to the Lanterna GUI thread. Widgets are touched only here. */
class GuiDispatcher(private val gui: TextGUI) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        try {
            gui.guiThread.invokeLater(block)
        } catch (_: IllegalStateException) {
            // GUI thread stopped (shutting down): drop the update.
        }
    }
}

object GuiContext {
    @Volatile lateinit var dispatcher: CoroutineDispatcher
}

@Suppress("UnusedReceiverParameter")
val Dispatchers.Gui: CoroutineDispatcher get() = GuiContext.dispatcher

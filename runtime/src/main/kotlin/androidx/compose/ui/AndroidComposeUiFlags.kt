// Compose for Android's feature switches, which desktop Compose doesn't have. Desktop Compose plays no system sounds and
// keeps none of these behaviours, so they're plain settings an app can write and read back.
package androidx.compose.ui

@ExperimentalComposeUiApi
object AndroidComposeUiFlags {
    /** Whether Compose calls the view's playSoundEffect for focus moves and clicks (never, on desktop). */
    @JvmField var isInteractionSoundEffectsEnabled: Boolean = true
}

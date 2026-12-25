// Coil's Android-only loader option: it limits Android's bitmap decoder, which the desktop doesn't use.
package coil3

fun ImageLoader.Builder.bitmapFactoryMaxParallelism(maxParallelism: Int): ImageLoader.Builder = this

// Shrinks the memory cache while the app is in the background; a desktop window is never put there.
fun ImageLoader.Builder.memoryCacheMaxSizePercentWhileInBackground(percent: Double): ImageLoader.Builder = this

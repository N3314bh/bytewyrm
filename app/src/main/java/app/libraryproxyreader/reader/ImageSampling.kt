package app.libraryproxyreader.reader

/** The power of two to shrink an image by while keeping it at least [minWidth] wide; 0 means never. */
fun sampleSizeFor(width: Int, minWidth: Int): Int {
    var sample = 1
    while (minWidth > 0 && width / (sample * 2) >= minWidth) sample *= 2
    return sample
}

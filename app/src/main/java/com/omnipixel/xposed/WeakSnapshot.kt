package com.omnipixel.xposed

/**
 * A copy of a weak-keyed collection (WeakHashMap keys / newSetFromMap(WeakHashMap)) that can't throw.
 * Kotlin's `toList()` reads `size` first and, for one element, calls `iterator().next()` without
 * `hasNext()`: if that key is collected in between, `next()` throws NoSuchElementException. On the
 * Pixel 7a (Beta 4) this hit LockScreen.placeAodIcons in the pre-draw every frame until the lock
 * screen's failure limit switched it off. `hasNext()` pins the next key, so this loop is safe.
 */
fun <T> Collection<T>.weakSnapshot(): List<T> {
    val out = ArrayList<T>(size)
    val it = iterator()
    while (it.hasNext()) out.add(it.next())
    return out
}

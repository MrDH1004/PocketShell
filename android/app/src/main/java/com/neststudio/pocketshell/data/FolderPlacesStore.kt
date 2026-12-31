package com.neststudio.pocketshell.data

import android.content.Context
import com.neststudio.pocketshell.core.FolderPlaces

/** [FolderPlaces] kept on the phone. */
class FolderPlacesStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("folder_places", Context.MODE_PRIVATE)

    fun get(key: String): FolderPlaces.Place? = FolderPlaces.decode(prefs.getString(key, null))

    fun put(key: String, place: FolderPlaces.Place) {
        val all = prefs.all.mapValues { FolderPlaces.decode(it.value as? String) } + (key to place)
        prefs.edit().apply {
            putString(key, FolderPlaces.encode(place))
            FolderPlaces.excess(all).forEach { remove(it) }
        }.apply()
    }
}

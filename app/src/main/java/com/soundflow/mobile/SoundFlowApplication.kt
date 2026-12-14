package com.soundflow.mobile

import android.app.Application
import android.util.Log
import com.soundflow.core.extraction.NewPipeInitializer

class SoundFlowApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        // Initialisation de NewPipeExtractor (recherche & flux YouTube)
        runCatching {
            NewPipeInitializer.init()
            Log.d("SoundFlow", "NewPipeExtractor initialisé avec succès !")
        }.onFailure { e ->
            Log.e("SoundFlow", "Échec de l'initialisation de NewPipeExtractor", e)
        }
    }
}

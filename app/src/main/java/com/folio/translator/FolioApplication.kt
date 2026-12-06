package com.folio.translator

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class FolioApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Repo.init(this)
        PDFBoxResourceLoader.init(this)
    }
}

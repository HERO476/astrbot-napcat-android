package io.github.hero476.astrbot

import android.app.Application
import io.github.hero476.astrbot.core.runtime.Phase0Runtime

class MobileApp : Application() {
    val runtime: Phase0Runtime by lazy { Phase0Runtime(this) }
}

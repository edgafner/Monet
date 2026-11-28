package com.gafner.monet.startup

import com.intellij.ide.AppLifecycleListener

/** Starts the one-time work when the IDE shows its welcome screen or its first frame, even with no project open. Called on the EDT. */
class StartOnceAppListener : AppLifecycleListener {
  override fun welcomeScreenDisplayed() {
    StartOnce.getInstance().triggerInBackground()
  }

  override fun appFrameCreated(commandLineArgs: List<String>) {
    StartOnce.getInstance().triggerInBackground()
  }
}

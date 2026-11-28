package com.gafner.monet.startup

import com.gafner.monet.link.LinkServer
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** For each opened project: the one-time start (no-op after the first), then the run file is rewritten with the project in it. */
class StartOnceActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    StartOnce.getInstance().trigger()
    LinkServer.getInstanceIfCreated()?.refreshProjects(including = project)
  }
}

package com.gafner.monet.link

import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManagerListener

/** Rewrites the run file without a project that was closed (spec §7.2). Registered in `Monet.backend.xml` (`applicationListeners`). */
class ProjectsListener : ProjectManagerListener {
  override fun projectClosed(project: Project) {
    LinkServer.getInstanceIfCreated()?.refreshProjects(excluding = project)
  }
}

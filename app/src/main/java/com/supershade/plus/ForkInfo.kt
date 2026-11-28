package com.supershade.plus

import com.supershade.BuildConfig

/** What identifies this fork of SuperShade. */
object ForkInfo {
    /**
     * The GitHub repository ("owner/name") whose releases carry this fork's updates, for the
     * in-app update check. The `plus-release` workflow passes the repository it builds in
     * (`-PupdateRepo=$GITHUB_REPOSITORY`), whose releases are signed with its own key. A local
     * build leaves it empty: the app never offers an update, and "Check for updates" says it is
     * up to date, rather than offer another project's APK signed with another key.
     */
    val UPDATE_REPO: String get() = BuildConfig.UPDATE_REPO
}

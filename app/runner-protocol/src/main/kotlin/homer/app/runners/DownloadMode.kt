package homer.app.runners

enum class DownloadMode {
    OVERLAY,

    OVERWRITE,

    /** Local extras absent remotely are deleted only after a fully successful download; a partial transfer or
     * missing remote path leaves the target untouched. Single-file downloads have no extras scope (OVERWRITE). See ADR-0055. */
    MIRROR,
}

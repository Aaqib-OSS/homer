package homer.app.runners

import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView

/**
 * One extraction: the destination plus the bounds and link policy every entry of it is held to, shared by
 * [TarStreams.extract] and [TarExtraction] (ADR-0047 rule 4). `maxDecompressedBytes` carries no default, so a
 * caller states its ceiling rather than inheriting a weaker one.
 */
data class TarExtractRequest(
    val local: Path,
    val mode: DownloadMode,
    val remoteIsDir: Boolean,
    val fileName: String,
    val sourceLabel: String,
    val maxDecompressedBytes: Long,
    val maxEntries: Int = TarStreams.MAX_EXTRACTED_ENTRIES,
    val posixViewLookup: ((Path, Boolean) -> PosixFileAttributeView?)? = null,
) {
    /** The destination every entry is resolved and contained under. */
    val root: Path = local.toAbsolutePath().normalize()
}

/** One pack: the source, the walk filters and the byte budget the tar is written under (ADR-0047 rule 4). */
data class TarPackRequest(
    val local: Path,
    val excludes: List<String> = emptyList(),
    val omitDirEntries: Set<String> = emptySet(),
    val singleFileEntryName: String? = null,
    val maxBytes: Long? = null,
)

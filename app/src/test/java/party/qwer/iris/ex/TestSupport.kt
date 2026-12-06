package party.qwer.iris.ex

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** 가짜 환경변수 — `System.getenv` 대신 넣는다. */
internal fun envOf(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

internal fun tempDir(prefix: String): File =
    Files.createTempDirectory("iris-ex-$prefix").toFile().also { it.deleteOnExit() }

internal fun permissionsOf(file: File): Set<PosixFilePermission> = Files.getPosixFilePermissions(file.toPath())

internal val OWNER_READ_WRITE = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)

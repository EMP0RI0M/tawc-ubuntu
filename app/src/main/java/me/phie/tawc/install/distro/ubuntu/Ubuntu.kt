package me.phie.tawc.install.distro.ubuntu

import me.phie.tawc.install.BootstrapFormat
import me.phie.tawc.install.BootstrapVerification
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.distro.BootstrapFlavor
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroBootstrap
import me.phie.tawc.install.distro.TarballBootstrap
import me.phie.tawc.install.distro.apt.AptCommon

internal sealed class Ubuntu(
    override val linuxArch: String,
    override val androidAbi: String,
    private val dpkgArch: String,
    private val repoUrl: String,
) : Distro {
    final override val key: String = Installation.DISTRO_UBUNTU
    final override val displayName: String = "Ubuntu 24.04 (Minimal)"
    final override val supported: Boolean = true
    final override val defaultLabel: String = "Ubuntu"
    final override val cacheKey: String = "$key-$linuxArch"

    final override val bootstrap: TarballBootstrap = TarballBootstrap(
        url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04-base-$dpkgArch.tar.gz",
        format = BootstrapFormat.GZIP,
        stripPrefix = null,
        verification = BootstrapVerification.ResolvedAtInstallTime,
    )

    final override fun resolveBootstrap(
        log: (String) -> Unit,
        mirrorProxy: MirrorProxy?,
        flavor: BootstrapFlavor,
    ): DistroBootstrap {
        log("ubuntu: resolving latest 24.04 $dpkgArch ubuntu-base tarball")
        val b = UbuntuBaseResolver.resolve(dpkgArch, mirrorProxy)
        val v = b.verification as BootstrapVerification.Sha256
        log("ubuntu: rootfs=${b.url} sha256=${v.expectedHex}")
        return b
    }

    final override val basePackages: List<String> = AptCommon.DEFAULT_BASE_PACKAGES

    final override fun configure(
        method: InstallationMethod,
        rootfs: String,
        mirrorProxy: MirrorProxy?,
        log: (String) -> Unit,
    ) = AptCommon.configure(
        method = method,
        rootfs = rootfs,
        suite = SUITE,
        repoUrl = repoUrl,
        signedBy = UBUNTU_ARCHIVE_KEYRING,
        mirrorProxy = mirrorProxy,
        log = log,
    )

    final override fun initPackageManager(method: InstallationMethod, rootfs: String, log: (String) -> Unit) =
        AptCommon.initPackageManager(method, rootfs, log)

    final override fun installBasePackages(method: InstallationMethod, rootfs: String, log: (String) -> Unit) =
        AptCommon.installBasePackages(method, rootfs, basePackages, log)

    final override val upgradeCommand: String = AptCommon.UPGRADE_COMMAND

    companion object {
        private const val SUITE = "noble"
        private const val UBUNTU_ARCHIVE_KEYRING = "/usr/share/keyrings/ubuntu-archive-keyring.gpg"
    }
}

internal object UbuntuX86_64 : Ubuntu(
    linuxArch = "x86_64",
    androidAbi = "x86_64",
    dpkgArch = "amd64",
    repoUrl = "http://archive.ubuntu.com/ubuntu",
)

internal object UbuntuAarch64 : Ubuntu(
    linuxArch = "aarch64",
    androidAbi = "arm64-v8a",
    dpkgArch = "arm64",
    repoUrl = "http://ports.ubuntu.com/ubuntu-ports",
)

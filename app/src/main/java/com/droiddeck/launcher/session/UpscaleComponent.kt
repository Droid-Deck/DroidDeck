package com.droiddeck.launcher.session

import android.content.Context
import android.os.Environment
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.GameUpscaler
import com.droiddeck.launcher.files.FileStamp
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.gpu.LsfgNpu
import com.droiddeck.launcher.gpu.SocNames
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The in-game upscaler's files on the device (see [GameUpscaler]):
 * - the bridge DLLs, built from tools/upscale/bridges, come in the "upscale" add-on pack;
 * - the Vulkan layer is in the APK (bionic games) and in the Linux runtime (PRoot games);
 * - the parts with no source to build from (AMD's FSR 4 SPIR-V and weights, Intel's XeSS 3 runtime, Qualcomm's
 *   QNN libraries for the Hexagon NPU) are fetched from Winlator-NeuralScale at a pinned commit and checked against
 *   the SHA-256 listed here, or copied from a folder of the same files under Download.
 * Everything lands under [GUEST_ROOT] in the rootfs, where both PRoot and bionic games read it.
 */
object UpscaleComponent {
    private const val TAG = "UpscaleComponent"
    const val UPSTREAM = "michaelisomer-cyber/Winlator-NeuralScale"
    const val UPSTREAM_COMMIT = "71c140d9e5586f659251c3ebc602f2d21923655c"
    const val XESS_COMMIT = "a0ab6b0f770e1a6786b4e68def46b4edb8baafd0"
    /** Qualcomm QAIRT 2.48.40.260702 runtime files (NeuralScale's version) with the v73/v75 ones NeuralScale lacks. */
    const val NPU_RELEASE = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/npu-qairt-2.48.40.260702"
    const val GUEST_ROOT = "/usr/local/lib/droiddeck-upscale"
    const val GUEST_RUN = "/run/droiddeck-hud/upscale"
    private const val LOCAL_COPY = "droiddeck-upscale"
    internal const val LAYER_LIBRARY = "libVkLayer_droiddeck_upscale.so"
    private const val BRIDGES_STAMP = ".pack"

    private data class CachedFile<T>(
        val path: String,
        val stamp: FileStamp,
        val value: T,
    )

    private val fileCacheLock = Any()
    private var cachedLaunchScan: CachedFile<GameUpscaler.LaunchScan?>? = null
    private var cachedStatus: CachedFile<GameUpscaler.Status?>? = null

    enum class Group { CORE, XESS, NPU }

    data class DataFile(
        val group: Group, val relative: String, val upstreamPath: String, val sha256: String, val size: Long,
        val commit: String = UPSTREAM_COMMIT,
        /** Fetched from here instead of the upstream tree. */
        val directUrl: String? = null,
        /** The HTP generation this file serves; null = every one. */
        val arch: String? = null,
    ) {
        val url get() = directUrl ?: "https://raw.githubusercontent.com/$UPSTREAM/$commit/$upstreamPath"
    }

    private fun npuFile(relative: String, sha256: String, size: Long, arch: String? = null) =
        DataFile(Group.NPU, relative, "", sha256, size, directUrl = "$NPU_RELEASE/${relative.substringAfterLast('/')}", arch = arch)

    val FILES = listOf(
        DataFile(Group.CORE, "fsr4/fsr3_accumulate.spv", "app/src/main/assets/fsr4/fsr3_accumulate.spv", "98054410f4d3b6fad3020b174982a5e68d2fc5a4d546a90f9e13ea646b32c180", 23840L),
        DataFile(Group.CORE, "fsr4/fsr3_prepare.spv", "app/src/main/assets/fsr4/fsr3_prepare.spv", "86e99b0e7e83e74729b016c3089deafdc9c2dc09b27305d009a8942dd0fe19da", 15036L),
        DataFile(Group.CORE, "fsr4/fsr3_rcas.spv", "app/src/main/assets/fsr4/fsr3_rcas.spv", "13e276049ecc18eb7b53f6de1f76f58eb1a60c6f4251870f3647b20478b05710", 11644L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/fsr411_full_zc_i8.wpack", "app/src/main/assets/fsr4/fsr411_full/performance/fsr411_full_zc_i8.wpack", "8d36bb959d23ede5bb409959736c0d0b718bae58b363779126c0235b0fd10f7c", 137424L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/fsr411_full_zc_s8.wpack", "app/src/main/assets/fsr4/fsr411_full/performance/fsr411_full_zc_s8.wpack", "ef445437e3d48c64f993a60407183f675d05aadd82c7c29b93e61c53308ab28e", 137256L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/initializers.bin", "app/src/main/assets/fsr4/fsr411_full/performance/initializers.bin", "a54e552ff69a3f7199861417f7ae461d1f67f636ab532c6ec9d8ea5d2963735a", 131072L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-00.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-00.spv", "d6a01100a56327713d2f7c1a768e41f8a31f2cadce5f37b7dac81630722ff5a2", 33116L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-01.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-01.spv", "759396dc2eccd731bebac13e8818568c8cc410150d24ed4cc01aa8b5ea873fbb", 58172L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-02.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-02.spv", "bdabc7c28f18c31ac8574856a386a268ae4d866f68a65e72b59bf3bad2235132", 3208L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-03.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-03.spv", "bcb4d1d01e33114c68bb13059577c280bb05b5a3af7218fdbc38e99883e0632d", 108840L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-04.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-04.spv", "d85b605d066d89178994ba835b6c3b267ed771de530117a5b9e6103d49e866e7", 3244L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-05.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-05.spv", "e44f0ccd272e4a85ad38894a38db7adae019d18660b166e6c28e82b328d7cc84", 109048L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-06.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-06.spv", "df469b6481234bf7b964a7c0ecf8a5829d84d1bc34fdb7c72e87014f82e31326", 3208L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-07.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-07.spv", "a873b766b2b8923aeb7d325a61cbea251cbac6450e708a23a7714c553ce577ff", 132572L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-08.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-08.spv", "c4aba5b9cd11100308aa2e3d8a4d39e66713c46c35edbe6496552764459a2228", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-09.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-09.spv", "d757fd28efbd09259f82918de5d3765784933d5b26eea56babe45fd6fefc5cfa", 190032L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-10.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-10.spv", "295873b3ecbd9db40cc4c50ecf15a72964d5846b96642d2e4743a9333382b557", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-11.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-11.spv", "73e05c6727408d5b1f472112c5d68060e9db9aaf918e892055e6619d5f0e4edc", 190032L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-12.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-12.spv", "007315c42072370919ac393b63a04a0ac025a802f927b490a6749bd6034c15fd", 3596L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-13.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-13.spv", "020929f63d8a70f90bd628a92c50b4049db89155d5e062bf03eb1e8cb8ee7c60", 497604L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-14.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-14.spv", "f26dc72bbe9ccc70e2cc2dc1f4b2a868baf3c2e470b4e76994f98c50674ec3d8", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-15.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-15.spv", "9487c52cec7e259f4cb212335e84db43c52902b4e3243afcd34305b95ad1b83b", 79128L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-16.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-16.spv", "55c48a8b7627343d996f7818ee6055e143d3b956b8f65911d6b6c337bd8f72ca", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-17.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-17.spv", "810636645f52d5b8c019206deb046e954af730fc13edaa6a00ebf66e686c3ac0", 79128L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-18.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-18.spv", "a3d130ad8fc6438766f3cdeb7e062d03291a25f6a5e439f71b905795cfc856ec", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-19.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-19.spv", "e1b576f7e8cedc46615a90f5d2026a43a525a2e43cfc66b62def8e700f55688a", 84476L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-20.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-20.spv", "70c2b7b4e55d665591b2dca3efddb6e99e6d393020722cec635fb8df3bd81bf1", 3596L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-21.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-21.spv", "bb1798794d6c8b0ad3760059bf36e2c396594226c0835202040a4a515a8beb01", 189952L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-22.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-22.spv", "b0545fc4c1886fa0a6252029eb6e3a2f999974bc0bc89539c8d6005c184d8a6f", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-23.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-23.spv", "e9aee05cec78f0659fa570bfc0f495a51d00d2bc80c4e99cde4106a3df51c35e", 61308L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-24.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-24.spv", "1e93b681a9264afc07f0ab41086474b3afaa2ff8d37b5b75c9ceae005e21e558", 3260L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-25.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-25.spv", "6292dd68a4da9370c7dabb3b192fe6958b1a12daffd92b7fa80ed6fe231e1e5d", 109064L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-26.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-26.spv", "abc2426ff739d25cba4d271cad08ec9f25056ae197a9727b7b7e72467ba49d28", 3224L),
        DataFile(Group.CORE, "fsr4/fsr411_full/performance/pass-27.spv", "app/src/main/assets/fsr4/fsr411_full/performance/pass-27.spv", "fa5fc1de4625915c25a637b091f26f32c398f4985a14392a48505cfac111aaea", 125196L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/initializers.bin", "app/src/main/assets/fsr4/fsr411_full/quality/initializers.bin", "a54e552ff69a3f7199861417f7ae461d1f67f636ab532c6ec9d8ea5d2963735a", 131072L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-00.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-00.spv", "d6a01100a56327713d2f7c1a768e41f8a31f2cadce5f37b7dac81630722ff5a2", 33116L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-01.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-01.spv", "759396dc2eccd731bebac13e8818568c8cc410150d24ed4cc01aa8b5ea873fbb", 58172L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-02.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-02.spv", "bdabc7c28f18c31ac8574856a386a268ae4d866f68a65e72b59bf3bad2235132", 3208L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-03.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-03.spv", "bcb4d1d01e33114c68bb13059577c280bb05b5a3af7218fdbc38e99883e0632d", 108840L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-04.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-04.spv", "d85b605d066d89178994ba835b6c3b267ed771de530117a5b9e6103d49e866e7", 3244L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-05.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-05.spv", "e44f0ccd272e4a85ad38894a38db7adae019d18660b166e6c28e82b328d7cc84", 109048L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-06.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-06.spv", "df469b6481234bf7b964a7c0ecf8a5829d84d1bc34fdb7c72e87014f82e31326", 3208L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-07.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-07.spv", "a873b766b2b8923aeb7d325a61cbea251cbac6450e708a23a7714c553ce577ff", 132572L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-08.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-08.spv", "c4aba5b9cd11100308aa2e3d8a4d39e66713c46c35edbe6496552764459a2228", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-09.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-09.spv", "d757fd28efbd09259f82918de5d3765784933d5b26eea56babe45fd6fefc5cfa", 190032L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-10.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-10.spv", "295873b3ecbd9db40cc4c50ecf15a72964d5846b96642d2e4743a9333382b557", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-11.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-11.spv", "73e05c6727408d5b1f472112c5d68060e9db9aaf918e892055e6619d5f0e4edc", 190032L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-12.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-12.spv", "007315c42072370919ac393b63a04a0ac025a802f927b490a6749bd6034c15fd", 3596L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-13.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-13.spv", "020929f63d8a70f90bd628a92c50b4049db89155d5e062bf03eb1e8cb8ee7c60", 497604L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-14.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-14.spv", "f26dc72bbe9ccc70e2cc2dc1f4b2a868baf3c2e470b4e76994f98c50674ec3d8", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-15.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-15.spv", "9487c52cec7e259f4cb212335e84db43c52902b4e3243afcd34305b95ad1b83b", 79128L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-16.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-16.spv", "55c48a8b7627343d996f7818ee6055e143d3b956b8f65911d6b6c337bd8f72ca", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-17.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-17.spv", "810636645f52d5b8c019206deb046e954af730fc13edaa6a00ebf66e686c3ac0", 79128L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-18.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-18.spv", "a3d130ad8fc6438766f3cdeb7e062d03291a25f6a5e439f71b905795cfc856ec", 4268L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-19.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-19.spv", "e1b576f7e8cedc46615a90f5d2026a43a525a2e43cfc66b62def8e700f55688a", 84476L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-20.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-20.spv", "70c2b7b4e55d665591b2dca3efddb6e99e6d393020722cec635fb8df3bd81bf1", 3596L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-21.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-21.spv", "bb1798794d6c8b0ad3760059bf36e2c396594226c0835202040a4a515a8beb01", 189952L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-22.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-22.spv", "b0545fc4c1886fa0a6252029eb6e3a2f999974bc0bc89539c8d6005c184d8a6f", 3580L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-23.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-23.spv", "e9aee05cec78f0659fa570bfc0f495a51d00d2bc80c4e99cde4106a3df51c35e", 61308L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-24.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-24.spv", "1e93b681a9264afc07f0ab41086474b3afaa2ff8d37b5b75c9ceae005e21e558", 3260L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-25.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-25.spv", "6292dd68a4da9370c7dabb3b192fe6958b1a12daffd92b7fa80ed6fe231e1e5d", 109064L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-26.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-26.spv", "abc2426ff739d25cba4d271cad08ec9f25056ae197a9727b7b7e72467ba49d28", 3224L),
        DataFile(Group.CORE, "fsr4/fsr411_full/quality/pass-27.spv", "app/src/main/assets/fsr4/fsr411_full/quality/pass-27.spv", "fa5fc1de4625915c25a637b091f26f32c398f4985a14392a48505cfac111aaea", 125196L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0000.spv", "app/src/main/assets/fsr4/fsr412_lite/0000.spv", "2ec08c00ba47d5812078073c68622101158762b2e885ae965afee39596243840", 97808L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0001.spv", "app/src/main/assets/fsr4/fsr412_lite/0001.spv", "ff1270ab046cd190e9edf0d76cc5d5fda34a27a2de719e8352b4dcaeeed3e3bb", 3456L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0002.spv", "app/src/main/assets/fsr4/fsr412_lite/0002.spv", "c47c6282830916e9314f0153c4abd782736b6cee3992e8db301937b42ec44141", 120964L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0003.spv", "app/src/main/assets/fsr4/fsr412_lite/0003.spv", "0797d2053df579930c2907a3f1e91c8a39c44cae4e471eca4c243075a787d572", 3492L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0004.spv", "app/src/main/assets/fsr4/fsr412_lite/0004.spv", "e7d3651fb730c8b543aaae332f760d352d555e3f8e5899c055b46fc007c80bbc", 3928L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0005.spv", "app/src/main/assets/fsr4/fsr412_lite/0005.spv", "0bacdbf39bead28f5012ca09a6d8243e501b3328065e29c2b5bdfc93f5ae3ffa", 201880L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0006.spv", "app/src/main/assets/fsr4/fsr412_lite/0006.spv", "f58da749701f226994560878cad3b98f01db0557feea4d9445ae84ed6b2049a2", 3892L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0007.spv", "app/src/main/assets/fsr4/fsr412_lite/0007.spv", "c8088556c624f601cb9adf280ba0a4b6fa54068c1f60a0ebc26c11dad81a44c3", 279304L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0008.spv", "app/src/main/assets/fsr4/fsr412_lite/0008.spv", "9e5f48d397020f1fd8706f554adce0adb88641cd06dd054252f1f2f58f1566e5", 3508L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0009.spv", "app/src/main/assets/fsr4/fsr412_lite/0009.spv", "23cc6f3c09546cbca7c70130de931324f9262d13a5f894ebedac78d0e94ef43f", 104052L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0010.spv", "app/src/main/assets/fsr4/fsr412_lite/0010.spv", "a60c0492e22ae608ba9b7e9d479db03ad198a8d9523edb7b65cc0eaef5829a29", 28988L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/0013.spv", "app/src/main/assets/fsr4/fsr412_lite/0013.spv", "05bbe60c6a0310044df99f2e7fe6af0b6644780305c98bc6fd6287de7b954cf0", 57232L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/fsr412_lite_zc_i8.wpack", "app/src/main/assets/fsr4/fsr412_lite/fsr412_lite_zc_i8.wpack", "5a00ff5e9a444708ce66b17a12fa8ffc2a3bdbd798399a0d26807de121ab2140", 27440L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/fsr412_lite_zc_s8.wpack", "app/src/main/assets/fsr4/fsr412_lite/fsr412_lite_zc_s8.wpack", "f45ab49039ad27041ebc6edd76de54d14246693445e53362d94b4a9514ae65a7", 27272L),
        DataFile(Group.CORE, "fsr4/fsr412_lite/weights.bin", "app/src/main/assets/fsr4/fsr412_lite/weights.bin", "4b9898da719dc2dca5dc45fd71dec5f80bdb9886a580fe3038af59efe637d55e", 27392L),
        DataFile(Group.CORE, "fsr4/sgsr2_activate.spv", "app/src/main/assets/fsr4/sgsr2_activate.spv", "45aabce377d4cc9522ea9d954d9f069e1618ac0c9656ef2be6fd317369ae3140", 13456L),
        DataFile(Group.CORE, "fsr4/sgsr2_convert.spv", "app/src/main/assets/fsr4/sgsr2_convert.spv", "71afffb95978f0dc61d3f39f266eb61e5c803b17574a3595726e4c55bb581872", 14600L),
        DataFile(Group.CORE, "fsr4/sgsr2_upscale.spv", "app/src/main/assets/fsr4/sgsr2_upscale.spv", "bf7fe1247894919349fef91f8fa41ee256cb58dd7cf87f682db43108f9dcd1ec", 29748L),
        // Upstream dropped Intel's XeSS runtime in cb3ae04e (v5.0-r2); DroidDeck keeps fetching it from a0ab6b0f.
        DataFile(Group.XESS, "xess/wl_xess_official.dll", "app/src/main/assets/fsr4_bridge/wl_xess_official.dll", "251659dd84a3e84de67c886a4186e01f3eca49b00641906fe38bb6b807e5d5b7", 77795704L, XESS_COMMIT),
        npuFile("fsr4/adsp/libQnnHtpV73Skel.so", "44f49cafe1926d414103390ebf7ebeb783daa0b9f89416085fea626745e34289", 11531512L, "v73"),
        npuFile("fsr4/adsp/libQnnHtpV75Skel.so", "94f1084222a63fe05e8e68421bedd727e71a882b82f3299d4081cf2c9dfed846", 11535612L, "v75"),
        npuFile("fsr4/adsp/libQnnHtpV79Skel.so", "974583f0cdc3d42de7a0633c9b987b160ad033a4cd53be30f9b5480b7e5a3213", 11702104L, "v79"),
        npuFile("fsr4/adsp/libQnnHtpV81Skel.so", "a0b9750d900a0afbba240e3506ba63ba91ec0e7f1b3a44de9afbb6818a665a32", 12606648L, "v81"),
        npuFile("jni/libQnnHtp.so", "6e6da5284060ca4369bb6fd3c6f2b661a9cebabb2cf4cf695cd77f558082265f", 3760136L),
        npuFile("jni/libQnnHtpNetRunExtensions.so", "9776e906cff859504e9e5fd5f9cbb0ec592d9ae6be312ef0650cb95eb8e3aef6", 1383928L),
        npuFile("jni/libQnnHtpPrepare.so", "cd31f94ae79ad402312e75262297d1e1073f85927d95f7905357a10b1d32a263", 87913152L),
        npuFile("jni/libQnnHtpV73Stub.so", "24c406e40bc0537a9ad8da220cdedc3ea81f64a9f04e54c7ae1d006e39a03b17", 754480L, "v73"),
        npuFile("jni/libQnnHtpV75Stub.so", "06a2af5d5145899c7f687669cb7c120710db8935aa9ac93b821ecff1a8142891", 754480L, "v75"),
        npuFile("jni/libQnnHtpV79Stub.so", "b3b4cca02e1f2cb5778ef9f18850814358d62a0b90123b25bb2806731a6af8b3", 754480L, "v79"),
        npuFile("jni/libQnnHtpV81Stub.so", "16188365d86ef09a9067e8e04b7fa1c604729d1870219b1bbf04ee904e6c3ffa", 777848L, "v81"),
        npuFile("jni/libQnnSystem.so", "4cd077547a939b131c4733391545d64bdc4f9d0c86de78793335ddd18348789e", 4052904L),
    )

    sealed interface State {
        data object Missing : State
        data class Downloading(val progress: Float) : State
        data object Ready : State
        data class Failed(val message: String) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val lock = Any()
    @Volatile private var busy = false
    /** Asked for while a fetch ran; the running worker fetches them next. Guarded by [lock]. */
    private var queued: Set<Group> = emptySet()
    private val queuedDone = mutableListOf<(Boolean) -> Unit>()

    fun root(context: Context) = File(LinuxRuntime.rootDir(context), GUEST_ROOT.removePrefix("/"))
    fun dataDir(context: Context) = File(root(context), "data")
    fun bridgesDir(context: Context) = File(root(context), "bridges")
    fun runDir(context: Context) = File(LinuxRuntime.rootDir(context), GUEST_RUN.removePrefix("/"))

    /** The NPU this phone has: its Hexagon HTP generation and whether its own QNN libraries run it. */
    data class Npu(val arch: String, val systemLibs: Boolean, val fromDsp: Boolean = false) : java.io.Serializable {
        val archSource: String get() = if (systemLibs) "phone's QNN" else if (fromDsp) "DSP" else "chip list"
    }

    internal val SYSTEM_QNN = listOf("libQnnHtp.so", "libQnnHtpPrepare.so", "libQnnSystem.so")
    private val SYSTEM_STUB = Regex("libQnnHtpV(\\d{2,3})Stub\\.so")

    /**
     * The HTP generation of the phone's own QNN runtime, when the vendor offers it to apps (listed in
     * public.libraries.txt): named by its one libQnnHtpV<NN>Stub.so. Null when absent or ambiguous.
     */
    internal fun systemNpuArch(libDir: File = File("/vendor/lib64"), publicList: File = File("/vendor/etc/public.libraries.txt")): String? {
        val listed = runCatching {
            publicList.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.substringBefore(' ') }.toSet()
        }.getOrNull() ?: return null
        if (!SYSTEM_QNN.all { it in listed && File(libDir, it).isFile }) return null
        val archs = libDir.list().orEmpty().filter { it in listed }.mapNotNull { SYSTEM_STUB.matchEntire(it)?.groupValues?.get(1) }.distinct()
        return archs.singleOrNull()?.let { "v$it" }
    }

    private val systemNpu: String? by lazy { runCatching { systemNpuArch() }.getOrNull() }

    /**
     * The HTP generation the bundled QNN files serve on this chip: v73 on the Snapdragon 8 Gen 2 (also QCS8550, AYN
     * Odin 2 / Odin 2 Portal) and 8s Gen 3, v75 on the 8 Gen 3, 8s Gen 4 and G3 Gen 3 (SG8350P, AYANEO Pocket FIT), v79
     * on the 8 Elite and the Dragonwing Q-8750 (CQ8725S, AYN Odin 3 / Odin 3 Portal), v81 on the 8 Elite Gen 5 / 8 Gen 5.
     * The platform names the chip only when the model is empty (other chips share "sun").
     */
    internal fun packArch(model: String, platform: String): String? {
        val soc = SocNames.normalizedModel(model)
        if (soc.isEmpty()) return PLATFORM_ARCH[platform.lowercase()]
        return MODEL_ARCH.firstOrNull { (prefix, _) -> soc.startsWith(prefix) }?.second
    }

    private val MODEL_ARCH = listOf(
        "SM8550" to "v73", "QCS8550" to "v73", "SM8635" to "v73",
        "SM8650" to "v75", "SM8735" to "v75", "SG8350" to "v75",
        "SM8750" to "v79", "CQ8725" to "v79",
        "SM8850" to "v81", "SM8845" to "v81",
    )
    private val PLATFORM_ARCH = mapOf("kalama" to "v73", "cliffs" to "v73", "pineapple" to "v75", "sun" to "v79", "canoe" to "v81")

    private val bundledArchs: Set<String> by lazy { FILES.mapNotNull { it.arch }.toSet() }

    private const val DSP_WAIT_MS = 3000L
    private val dspArch = AtomicReference<Int?>(null)
    private val dspQuery: FutureTask<Int> by lazy {
        FutureTask {
            runCatching { LsfgNpu.dspArch() }.onFailure { Log.w(TAG, "DSP architecture query failed", it) }.getOrDefault(0)
                .also { Log.i(TAG, "DSP architecture: ${if (it > 0) "v$it" else "no answer"}") }
        }.also { Thread(it, "npu-dsp-arch").apply { isDaemon = true }.start() }
    }

    private fun reportedArch(): Int = settledArch(dspQuery, dspArch, Looper.myLooper() != Looper.getMainLooper(), DSP_WAIT_MS)

    private fun archSettled(): Boolean = systemNpu != null || Looper.myLooper() != Looper.getMainLooper() || dspArch.get() != null

    internal fun settledArch(query: Future<Int>, settled: AtomicReference<Int?>, canWait: Boolean, waitMs: Long): Int {
        settled.get()?.let { return it }
        if (!canWait && !query.isDone) return 0
        val answer = try {
            query.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            0
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return 0
        }
        settled.compareAndSet(null, answer)
        return settled.get() ?: answer
    }

    /** The NPU files [groups] need here: the shared runtime plus the stub and skel of [arch]; all of them when it is unknown. */
    internal fun wantedFiles(groups: Set<Group>, arch: String?): List<DataFile> =
        FILES.filter { it.group in groups && (it.arch == null || arch == null || it.arch == arch) }

    /** The HTP generation whose files to fetch: the working NPU's, or the one a switched-off NPU would use. */
    private fun fileArch(): String? = runCatching { npuArch() ?: npuOffArch() }.getOrNull()

    private val FASTRPC_NODES = listOf("/dev/fastrpc-cdsp", "/dev/fastrpc-cdsp-secure", "/dev/adsprpc-smd")
    private val CDSPRPC_LIBS = listOf("/vendor/lib64/libcdsprpc.so", "/system/vendor/lib64/libcdsprpc.so")

    /**
     * FastRPC to the compute DSP is there now. Checked on every call, never kept: the Odin 3 Portal's NPU is off at
     * stock and its device node only appears once a kernel module switches it on, possibly after the app started.
     */
    internal fun fastRpcNow(nodes: List<String> = FASTRPC_NODES, libs: List<String> = CDSPRPC_LIBS): Boolean =
        nodes.any { File(it).exists() } && libs.any { File(it).isFile }

    private fun platform(): String = runCatching { GpuInfo.systemProperty("ro.board.platform") }.getOrDefault("")

    /**
     * This phone's NPU, or null. The phone's own QNN runtime first (any HTP generation, nothing to download);
     * else the bundled QNN files, for the generation the DSP reports or [packArch] when it gives no usable answer. Either way only while FastRPC is there ([fastRpcNow]).
     */
    fun npu(model: String = SocNames.model(), fastRpc: Boolean = fastRpcNow()): Npu? =
        npu(model, fastRpc, systemNpu, ::reportedArch)

    internal fun npu(model: String, fastRpc: Boolean, system: String?, reported: () -> Int): Npu? {
        if (!fastRpc) return null
        system?.let { return Npu(it, systemLibs = true) }
        val listed = packArch(model, platform()) ?: return null
        val dsp = "v${reported()}".takeIf { it in bundledArchs }
        return Npu(dsp ?: listed, systemLibs = false, fromDsp = dsp != null)
    }

    fun npuArch(model: String = SocNames.model()): String? = npu(model)?.arch

    /** The chip has an NPU these files serve but it is switched off now (the Odin 3 Portal at stock). */
    fun npuSwitchedOff(model: String = SocNames.model(), fastRpc: Boolean = fastRpcNow()): Boolean =
        npu(model, fastRpc) == null && npuOffArch(model, fastRpc) != null

    /**
     * The chip has an NPU these files serve but FastRPC is missing: the NPU is switched off (the Odin 3 Portal at
     * stock). Null when the NPU works or the chip has none.
     */
    fun npuOffArch(model: String = SocNames.model(), fastRpc: Boolean = fastRpcNow()): String? =
        if (fastRpc) null else systemNpu ?: packArch(model, platform())

    fun groups(engine: GameUpscaler.Engine, npu: Boolean = npuArch() != null): Set<Group> = buildSet {
        add(Group.CORE)
        if (engine == GameUpscaler.Engine.XESS) add(Group.XESS)
        if (engine.npu && npu && UpscaleComponent.npu()?.systemLibs != true) add(Group.NPU)
    }

    /** The bridge DLLs (tools/upscale/bridges/build.sh), each in both Wine PE folders. */
    private val BRIDGE_NAMES = listOf(
        "_nvngx.dll", "amd_fidelityfx_dx12.dll", "amd_fidelityfx_loader_dx12.dll", "amd_fidelityfx_upscaler_dx12.dll",
        "amd_fidelityfx_upscaler_vk.dll", "amd_fidelityfx_vk.dll", "ffx_fsr2_api_x64.dll", "ffx_fsr3upscaler_x64.dll",
        "libxess.dll", "nvapi64.dll", "nvngx.dll", "nvngx_dlss.dll",
    )
    internal val BRIDGE_FILES = listOf("x86_64-windows", "aarch64-windows").flatMap { arch -> BRIDGE_NAMES.map { "$arch/$it" } }

    fun filesReady(context: Context, groups: Set<Group>, arch: String? = fileArch()): Boolean =
        wantedFiles(groups, arch).all { f -> File(dataDir(context), f.relative).let { it.isFile && it.length() == f.size } }

    fun bridgesReady(context: Context): Boolean =
        BRIDGE_FILES.all { File(bridgesDir(context), it).let { f -> f.isFile && f.length() > 0 } }

    /** Everything a game with [groups] needs: the data files and the bridge DLLs. */
    fun ready(context: Context, groups: Set<Group>): Boolean = filesReady(context, groups) && bridgesReady(context)

    /**
     * Fetches what [groups] still lack (data files, then the bridge DLLs) in the background. Asked for while another
     * fetch runs, [groups] are fetched right after it.
     */
    fun ensure(context: Context, groups: Set<Group>, onDone: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        if ((Group.NPU !in groups || archSettled()) && ready(app, groups)) {
            mutableState.value = State.Ready
            onDone(true)
            return
        }
        synchronized(lock) {
            if (busy) {
                queued = queued + groups
                queuedDone += onDone
                return
            }
            busy = true
        }
        Thread({
            var wanted = groups
            var callbacks = listOf(onDone)
            while (true) {
                val ok = fetch(app, wanted)
                val next = synchronized(lock) {
                    if (queued.isEmpty()) {
                        busy = false
                        null
                    } else {
                        (queued to queuedDone.toList()).also {
                            queued = emptySet()
                            queuedDone.clear()
                        }
                    }
                }
                callbacks.forEach { done -> runCatching { done(ok) }.onFailure { Log.w(TAG, "upscaler files callback failed", it) } }
                if (next == null) break
                wanted = next.first
                callbacks = next.second
            }
        }, "upscale-files").start()
    }

    private fun fetch(app: Context, groups: Set<Group>): Boolean = try {
        val arch = fileArch()
        val files = filesReady(app, groups, arch) || download(app, groups, arch)
        // Staged DLLs are refreshed when the pack or local copy changed; a download only when none are staged.
        val bridges = files && (if (bridgesReady(app)) stageBridges(app) else fetchBridges(app))
        when {
            bridges -> mutableState.value = State.Ready
            files -> mutableState.value = State.Failed("upscaler DLLs not installed")
        }
        bridges
    } catch (e: Exception) {
        Log.w(TAG, "upscaler files not fetched", e)
        mutableState.value = State.Failed(e.message ?: e.javaClass.simpleName)
        false
    }

    private fun download(context: Context, groups: Set<Group>, arch: String?): Boolean {
        val wanted = wantedFiles(groups, arch)
        val missing = wanted.filter { f -> File(dataDir(context), f.relative).let { !it.isFile || it.length() != f.size } }
        val total = missing.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        mutableState.value = State.Downloading(0f)
        for (f in missing) {
            val target = File(dataDir(context), f.relative)
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            val ok = copyLocal(context, f, part) || Downloader.downloadFile(f.url, part, true, f.sha256) { p ->
                mutableState.value = State.Downloading(((done + p * f.size) / total).coerceIn(0f, 1f))
            }
            if (!ok || !part.renameTo(target)) {
                part.delete()
                val reason = Downloader.lastFailure() ?: "could not fetch ${f.relative}"
                mutableState.value = State.Failed(reason)
                Log.w(TAG, "upscaler file ${f.relative} not fetched: $reason")
                return false
            }
            if (f.group == Group.NPU) {
                target.setReadable(true, false)
                target.setExecutable(true, false)
            }
            done += f.size
            mutableState.value = State.Downloading((done.toFloat() / total).coerceIn(0f, 1f))
        }
        Log.i(TAG, "upscaler files ready (${wanted.size} files, groups $groups)")
        return true
    }

    /**
     * Folders that may hold a local copy (same layout as the upstream tree): the app's own external
     * files folders, readable without any storage permission, then Download/droiddeck-upscale.
     */
    @Suppress("DEPRECATION")
    private fun localRoots(context: Context): List<File> =
        context.getExternalFilesDirs(null).orEmpty().filterNotNull().map { File(it, LOCAL_COPY) } +
            File(Environment.getExternalStorageDirectory(), "Download/$LOCAL_COPY")

    /** A local copy of [f] (see [localRoots]), used when its SHA-256 matches. */
    private fun copyLocal(context: Context, f: DataFile, part: File): Boolean = localRoots(context).any { root ->
        runCatching {
            val local = File(root, f.relative)
            if (!local.isFile || !local.canRead() || local.length() != f.size || sha256(local) != f.sha256) return@runCatching false
            local.inputStream().use { input -> part.outputStream().use { output -> input.copyTo(output, 1 shl 20) } }
            sha256(part) == f.sha256
        }.getOrDefault(false)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The add-on pack's bridges/ (fetched now when there is no local copy), staged into the rootfs. */
    private fun fetchBridges(context: Context): Boolean {
        val pack = AddonPack.UPSCALE
        if (!pack.installed(context) && localBridges(context) == null && pack.available) pack.await(context)
        return stageBridges(context)
    }

    /** Content hash of a local bridges/ tree: CI builds every DLL with the same date, and sizes often stay the same. */
    internal fun localVersion(source: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (name in BRIDGE_FILES) {
            digest.update(name.toByteArray())
            digest.update(sha256(File(source, name)).toByteArray())
        }
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    /** A complete, readable bridges/ tree in one of [localRoots]: builds without a published pack. */
    private fun localBridges(context: Context): File? = localRoots(context).map { File(it, "bridges") }.firstOrNull { dir ->
        runCatching { BRIDGE_FILES.all { File(dir, it).let { f -> f.isFile && f.canRead() && f.length() > 0 } } }.getOrDefault(false)
    }

    /**
     * Copies the bridge DLLs from the add-on pack (or the local tree) into the rootfs, once per version. True only
     * when every one of [BRIDGE_FILES] is in place afterwards.
     */
    @Synchronized
    fun stageBridges(context: Context): Boolean {
        val packDir = AddonPack.UPSCALE.takeIf { it.installed(context) }?.dir(context)
        val pack = packDir?.let { File(it, "bridges") }
        val source = pack?.takeIf { dir -> BRIDGE_FILES.all { File(dir, it).isFile } } ?: localBridges(context)
        if (source == null) {
            val ready = bridgesReady(context)
            if (!ready) Log.w(TAG, "upscaler bridges: no add-on pack and no readable local copy")
            return ready
        }
        val version = if (packDir != null && source == pack) packDir.name else "local-" + localVersion(source)
        val target = bridgesDir(context)
        val stamp = File(target, BRIDGES_STAMP)
        if (bridgesReady(context) && runCatching { stamp.readText() }.getOrNull() == version) return true
        var copied = 0
        for (name in BRIDGE_FILES) {
            val from = File(source, name)
            val out = File(target, name)
            out.parentFile?.mkdirs()
            val staged = File(out.path + ".staged")
            val ok = runCatching {
                from.inputStream().use { input -> staged.outputStream().use { output -> input.copyTo(output) } }
                staged.length() == from.length() && staged.renameTo(out)
            }.getOrDefault(false)
            staged.delete()
            if (ok) copied++ else Log.w(TAG, "upscaler bridge $name not staged from $source")
        }
        val ok = copied == BRIDGE_FILES.size && bridgesReady(context)
        if (ok) runCatching { stamp.writeText(version) }
        Log.i(TAG, "upscaler bridges staged from $version: $copied/${BRIDGE_FILES.size} files")
        return ok
    }

    /** The bionic layer's manifest (the layer itself is the APK's native library). */
    fun bionicLayerDir(context: Context): File {
        val dir = File(context.filesDir, "upscale/layer")
        val library = File(context.applicationInfo.nativeLibraryDir, LAYER_LIBRARY)
        val manifest = """{
  "file_format_version": "1.0.0",
  "layer": {
    "name": "VK_LAYER_DROIDDECK_upscale",
    "type": "GLOBAL",
    "library_path": "${library.absolutePath}",
    "api_version": "1.3.275",
    "implementation_version": "1",
    "description": "DroidDeck in-game upscaler (FSR 4, XeSS 3, Hexagon NPU)",
    "enable_environment": { "DROIDDECK_UPSCALE": "1" },
    "disable_environment": { "DROIDDECK_UPSCALE_DISABLE": "1" }
  }
}
"""
        runCatching {
            dir.mkdirs()
            val file = File(dir, "VK_LAYER_DROIDDECK_upscale.json")
            if (!file.isFile || file.readText() != manifest) file.writeText(manifest)
        }.onFailure { Log.w(TAG, "could not write the upscaler layer manifest", it) }
        return dir
    }

    /** Session-wide guest variables: whether NPU engines can run here (and its HTP generation), and the bionic layer's manifest folder. */
    fun guestEnv(context: Context): List<String> {
        runCatching { runDir(context).mkdirs() }
        val fastRpc = fastRpcNow()
        val here = npu(fastRpc = fastRpc)
        // With the NPU switched off the arch still goes along: droiddeck-game-env checks FastRPC again at each launch.
        val arch = here?.arch ?: npuOffArch(fastRpc = fastRpc)
        return listOfNotNull(
            "DROIDDECK_UPSCALE_NPU=" + (if (here != null) "1" else "0"),
            arch?.let { "DROIDDECK_UPSCALE_HTP_ARCH=$it" },
            "DROIDDECK_UPSCALE_LAYER=" + bionicLayerDir(context).absolutePath,
        )
    }

    /**
     * Fetches what the games' upscaler settings need, at session start; nothing while no game has the upscaler on (it is
     * opt-in). Then the NPU graph caches are linked and, when a game uses an NPU engine, built in their own process
     * ([UpscaleNpuCache]).
     */
    fun prepare(context: Context) {
        val config = runCatching { GameEnvironmentStore.read(context) }.getOrNull() ?: return
        val choices = config.games.keys.mapNotNull { GameUpscaler.choice(config, it) }
        // Runs on the session-start thread, before the game copies the DLLs: ensure() returns at once when DLLs are
        // staged, so a newer pack or local copy is staged here.
        if (bridgesReady(context)) runCatching { stageBridges(context) }.onFailure { Log.w(TAG, "upscaler DLLs not refreshed", it) }
        if (choices.isEmpty()) return
        val npu = npuArch() != null
        val wantNpu = npu && choices.any { it.engine.npu }
        ensure(context, choices.flatMap { groups(it.engine, npu) }.toSet()) { ok ->
            if (ok) UpscaleNpuCache.afterFiles(context, prep = wantNpu)
        }
    }

    /** What droiddeck-game-env found at the last launch (UPSCALE_RUN/game), or null. */
    fun launchScan(context: Context): GameUpscaler.LaunchScan? =
        launchScanFile(File(runDir(context), "game"))

    internal fun launchScanFile(
        file: File,
        nowMs: Long = System.currentTimeMillis(),
        stampOf: (File) -> FileStamp? = FileStamp::read,
        onRead: (() -> Unit)? = null,
    ): GameUpscaler.LaunchScan? {
        val stamp = stampOf(file)?.takeIf { it.isFile }
        if (stamp == null) {
            synchronized(fileCacheLock) {
                if (cachedLaunchScan?.path == file.path) cachedLaunchScan = null
            }
            return null
        }
        val stable = stamp.settled(nowMs)
        if (stable) {
            synchronized(fileCacheLock) {
                cachedLaunchScan?.let { cached ->
                    if (cached.path == file.path && cached.stamp == stamp) return cached.value
                }
            }
        }
        onRead?.invoke()
        val text = runCatching { file.readText() }.getOrNull()
        if (text == null) {
            synchronized(fileCacheLock) {
                if (cachedLaunchScan?.path == file.path) cachedLaunchScan = null
            }
            return null
        }
        val after = stampOf(file)
        val parsed = runCatching { GameUpscaler.parseLaunchScan(text, (after ?: stamp).modifiedMs) }.getOrNull()
        val unchanged = stable && after == stamp
        synchronized(fileCacheLock) {
            if (unchanged) {
                cachedLaunchScan = CachedFile(file.path, stamp, parsed)
            } else if (cachedLaunchScan?.path == file.path) {
                cachedLaunchScan = null
            }
        }
        return parsed
    }

    /**
     * The layer runs for the game started last but has had no frame from it yet (the game's own DLSS / XeSS / FSR option
     * is off): the status file is from after that launch, switched on, not active.
     */
    fun waiting(context: Context): Boolean {
        val scan = launchScan(context)?.takeIf { it.on } ?: return false
        val file = File(runDir(context), "status")
        if (!file.isFile || file.lastModified() < scan.timestampMs) return false
        val st = runCatching { GameUpscaler.parseStatus(file.readText()) }.getOrNull() ?: return false
        return st.enabled && !st.active
    }

    /** The in-game menu's changes, one after another in the order picked: the last pick sets both the live engine and the saved choice. */
    private val liveChanges = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "upscale-live") }

    fun inOrder(change: () -> Unit) {
        liveChanges.execute { runCatching(change).onFailure { Log.w(TAG, "upscaler change failed", it) } }
    }

    /** Live switch while a game runs: the layer polls this file (fsr4_layer.c read_live_ctrl). */
    fun writeControl(context: Context, engine: GameUpscaler.Engine, sharpness: Int, npuSync: Boolean, enabled: Boolean = true) {
        runCatching {
            val dir = runDir(context).apply { mkdirs() }
            val ctrl = File(dir, "ctrl")
            val staged = File.createTempFile("ctrl.", ".tmp", dir)
            val effective = GameUpscaler.effectiveEngine(engine, npuArch() != null)
            try {
                staged.writeText(GameUpscaler.controlText(effective, sharpness, npuSync, enabled))
                if (!staged.renameTo(ctrl)) throw java.io.IOException("could not replace $ctrl")
            } finally {
                staged.delete()
            }
        }.onFailure { Log.w(TAG, "could not write the upscaler control file", it) }
    }

    /** The engine in the control file now: droiddeck-game-env's at launch, or the in-game menu's since. */
    fun liveEngine(context: Context): GameUpscaler.Engine? = runCatching {
        File(runDir(context), "ctrl").readLines().firstOrNull { it.startsWith("backend=") }
            ?.substringAfter('=')?.let { GameUpscaler.Engine.byId(it) }
    }.getOrNull()

    /**
     * Intel's XeSS runtime is in the system32 of the game started last, where droiddeck-game-env (upscale_xess) puts it
     * at launch. A running game only loads it from there: one fetched later reaches the game at its next launch.
     * droiddeck-game-env checks the prefix the game started from (a game can have one in several libraries).
     */
    fun xessPlaced(context: Context): Boolean = launchScan(context)?.xess == true

    private const val OUTPUT_PREFS = "upscaler-output"

    /** "1280x720" as 1280 to 720; null for anything else. */
    internal fun parseSize(text: String?): Pair<Int, Int>? {
        val parts = text?.trim()?.split('x', 'X', '×') ?: return null
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    /**
     * Remembers the size the layer upscales the last launched game to, so that game's Render size choices can be
     * labelled with real sizes (the game's own resolution, which DroidDeck does not know before it runs).
     */
    fun noteOutput(context: Context, status: GameUpscaler.Status?) {
        if (status == null || !status.active) return
        val size = parseSize(status.output) ?: return
        val app = launchScan(context)?.appId?.takeIf { it.isNotEmpty() } ?: return
        val text = "${size.first}x${size.second}"
        val prefs = context.getSharedPreferences(OUTPUT_PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(app, null) != text) prefs.edit().putString(app, text).apply()
    }

    /**
     * The output size the layer last upscaled [scope] to, if known. For the game launched last it is read from the
     * layer's status file, which keeps its last values after the game ends: so it is known even when neither the HUD
     * row nor the drawer was open while the game ran ([noteOutput] only runs from those).
     */
    fun lastOutput(context: Context, scope: String): Pair<Int, Int>? {
        val prefs = context.getSharedPreferences(OUTPUT_PREFS, Context.MODE_PRIVATE)
        val scan = launchScan(context)
        if (scan != null && scan.appId == scope) {
            val file = File(runDir(context), "status")
            val fromLayer = runCatching {
                if (file.isFile && file.lastModified() >= scan.timestampMs) GameUpscaler.parseStatus(file.readText()) else null
            }.getOrNull()?.let { parseSize(it.output) }
            if (fromLayer != null) {
                val text = "${fromLayer.first}x${fromLayer.second}"
                if (prefs.getString(scope, null) != text) prefs.edit().putString(scope, text).apply()
                return fromLayer
            }
        }
        return parseSize(prefs.getString(scope, null))
    }

    /**
     * The size Render size labels use before the game has run with the upscaler: the session's output (the running one,
     * else the one the launch would pick from the display settings), or the game resolution DroidDeck sets on it.
     */
    fun gameOutputGuess(context: Context, config: GameEnvironment.Config?, scope: String): Pair<Int, Int> {
        val noSteam = config?.let { GameEnvironment.gameNoSteam(it, scope) } == true
        return gameOutputGuess(config, scope, if (SessionState.running) SessionState.output else launchOutput(context, noSteam))
    }

    internal fun gameOutputGuess(config: GameEnvironment.Config?, scope: String, output: SessionDisplay.Output): Pair<Int, Int> {
        val noSteam = config?.let { GameEnvironment.gameNoSteam(it, scope) } == true
        val resolution = config?.let { runCatching { GameEnvironment.gameResolution(it, scope) }.getOrNull() }
        return if (noSteam && resolution != null) com.droiddeck.launcher.core.GameResolution.resolve(resolution, output.unscaled)
            else output.size
    }

    /** The output a new session gets from the display settings (SessionActivity.outputSize, landscape). */
    private fun launchOutput(context: Context, noSteam: Boolean): SessionDisplay.Output = runCatching {
        val panel = SessionDisplay.panelSize(context)
        val mode = SessionPrefs.displayMode(context, if (noSteam) SessionService.MODE_RUN else SessionService.MODE_STEAM,
            if (noSteam) NoSteamLaunch.PROTON_RUN else null)
        SessionDisplay.resolveOutput(panel, SessionPrefs.resolutionChoice(context, mode, panel, nativeSteamDefault = !noSteam))
    }.getOrElse { SessionDisplay.Output(SessionDisplay.screenSize(SessionDisplay.panelSize(context))) }

    /** What the layer reports, if it wrote in the last few seconds and since the last launch scan. */
    fun status(context: Context, nowMs: Long = System.currentTimeMillis()): GameUpscaler.Status? =
        freshStatus(File(runDir(context), "status"), launchScan(context)?.timestampMs, nowMs)

    /** A status written before [launchedMs] is the previous game's: droiddeck-game-env leaves it at the next launch. */
    internal fun freshStatus(
        file: File,
        launchedMs: Long?,
        nowMs: Long,
        stampOf: (File) -> FileStamp? = FileStamp::read,
        onRead: (() -> Unit)? = null,
    ): GameUpscaler.Status? {
        val stamp = stampOf(file)?.takeIf { it.isFile }
        if (stamp == null) {
            synchronized(fileCacheLock) {
                if (cachedStatus?.path == file.path) cachedStatus = null
            }
            return null
        }
        val modified = stamp.modifiedMs
        if (nowMs - modified > 5000 || (launchedMs != null && modified < launchedMs)) return null
        val stable = stamp.settled(nowMs)
        if (stable) {
            synchronized(fileCacheLock) {
                cachedStatus?.let { cached ->
                    if (cached.path == file.path && cached.stamp == stamp) return cached.value
                }
            }
        }
        onRead?.invoke()
        val text = runCatching { file.readText() }.getOrNull()
        if (text == null) {
            synchronized(fileCacheLock) {
                if (cachedStatus?.path == file.path) cachedStatus = null
            }
            return null
        }
        val parsed = runCatching { GameUpscaler.parseStatus(text) }.getOrNull()
        val unchanged = stable && stampOf(file) == stamp
        synchronized(fileCacheLock) {
            if (unchanged) {
                cachedStatus = CachedFile(file.path, stamp, parsed)
            } else if (cachedStatus?.path == file.path) {
                cachedStatus = null
            }
        }
        return parsed
    }

    internal fun clearFileCaches() {
        synchronized(fileCacheLock) {
            cachedLaunchScan = null
            cachedStatus = null
        }
    }

    fun anyGame(config: GameEnvironment.Config): Boolean = config.games.keys.any { GameUpscaler.choice(config, it) != null }
}

package app.auloud.player.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NeuralStreamFactoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val arm64 = listOf("arm64-v8a")
    private val armv7 = listOf("armeabi-v7a")

    private fun createPiperDir(
        name: String,
        modelContent: String = "piper-lessac-model",
        tokensContent: String? = "piper-tokens",
        espeakFileContent: ByteArray? = byteArrayOf(1, 2, 3),
        espeakAsFile: Boolean = false,
        extraOnnxName: String? = null,
        extraMarkerFile: String? = null,
    ): File {
        val dir = folder.newFolder(name)
        File(dir, "$PIPER_LESSAC_STEM.onnx").writeText(modelContent)
        if (extraOnnxName != null) {
            File(dir, "$extraOnnxName.onnx").writeText("other-piper-model")
        }
        if (tokensContent != null) {
            File(dir, PIPER_TOKENS_FILENAME).writeText(tokensContent)
        }
        val espeak = File(dir, PIPER_ESPEAK_DIRNAME)
        if (espeakAsFile) {
            espeak.writeText("not-a-dir")
        } else if (espeakFileContent != null) {
            espeak.mkdirs()
            if (espeakFileContent.isNotEmpty()) {
                File(espeak, "phontab").writeBytes(espeakFileContent)
            }
        }
        if (extraMarkerFile != null) {
            File(dir, extraMarkerFile).writeText("marker")
        }
        return dir
    }

    private fun createKittenDir(
        name: String,
        modelName: String = "model.fp32.onnx",
        modelContent: String = "kitten-nano-fp32-model",
        tokensContent: String? = "kitten-tokens",
        voicesContent: String? = "kitten-voices",
        espeakFileContent: ByteArray? = byteArrayOf(4, 5, 6),
        espeakAsFile: Boolean = false,
        packJson: String? = null,
        extraModelName: String? = null,
    ): File {
        val dir = folder.newFolder(name)
        File(dir, modelName).writeText(modelContent)
        if (extraModelName != null) {
            File(dir, extraModelName).writeText("different-kitten-model")
        }
        if (tokensContent != null) {
            File(dir, KITTEN_TOKENS_FILENAME).writeText(tokensContent)
        }
        if (voicesContent != null) {
            File(dir, KITTEN_VOICES_FILENAME).writeText(voicesContent)
        }
        val espeak = File(dir, KITTEN_ESPEAK_DIRNAME)
        if (espeakAsFile) {
            espeak.writeText("not-a-dir")
        } else if (espeakFileContent != null) {
            espeak.mkdirs()
            if (espeakFileContent.isNotEmpty()) {
                File(espeak, "phontab").writeBytes(espeakFileContent)
            }
        }
        if (packJson != null) {
            File(dir, KITTEN_PACK_FILENAME).writeText(packJson)
        }
        return dir
    }

    private fun policyFor(piperDir: File? = null, kittenDir: File? = null): NeuralPackPolicy =
        NeuralPackPolicy(
            piper = listOf(if (piperDir != null) {
                PiperPackSpec(
                    voiceStem = PIPER_LESSAC_STEM,
                    modelSha256 = sha256HexOrNull(File(piperDir, "$PIPER_LESSAC_STEM.onnx"))!!,
                    tokensSha256 = sha256HexOrNull(File(piperDir, PIPER_TOKENS_FILENAME))!!,
                )
            } else {
                PiperPackSpec()
            }),
            kitten = if (kittenDir != null) {
                val model = detectKittenPack(kittenDir)!!.model
                KittenPackSpec(
                    modelSha256 = sha256HexOrNull(model)!!,
                    tokensSha256 = sha256HexOrNull(File(kittenDir, KITTEN_TOKENS_FILENAME))!!,
                    voicesSha256 = sha256HexOrNull(File(kittenDir, KITTEN_VOICES_FILENAME))!!,
                    maxSpeakers = NANO_FP32_SPEAKER_COUNT,
                )
            } else {
                KittenPackSpec()
            },
        )

    private fun packOf(dir: File): ModelPack {
        val voices = dir.listFiles()
            ?.filter { it.isFile && it.extension == "onnx" }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            .orEmpty()
        return ModelPack(
            label = dir.name,
            dirPath = dir.absolutePath,
            voices = voices,
            bytesTotal = 0L,
        )
    }

    private fun countingSha256(counts: MutableMap<String, Int>): (File) -> String? = { file ->
        val key = file.absolutePath
        counts[key] = (counts[key] ?: 0) + 1
        sha256HexOrNull(file)
    }

    @Test
    fun joeNarratesAloneOrWithLessacDialogueAndEachPackIsVerified() {
        val lessac = createPiperDir("lessac")
        val joe = createPiperDir("joe", extraOnnxName = JOE_MEDIUM.voiceStem)
        File(joe, "$PIPER_LESSAC_STEM.onnx").delete()
        val model = File(joe, "${JOE_MEDIUM.voiceStem}.onnx")
        val spec = JOE_MEDIUM.copy(
            modelSha256 = checkNotNull(sha256HexOrNull(model)),
            tokensSha256 = checkNotNull(sha256HexOrNull(File(joe, PIPER_TOKENS_FILENAME)))
        )
        val base = policyFor(lessac)
        val policy = base.copy(piper = base.piper + spec)
        val packs = listOf(packOf(joe), packOf(lessac))
        for (dialogue in listOf(spec.voiceId, PIPER_LESSAC_VOICE_ID)) {
            val driver = checkNotNull(neuralStreamDriver(packs, spec.voiceId, dialogue, abis = arm64, policy = policy))
            try {
                assertEquals(setOf(spec.voiceId, dialogue), driver.offlineVoiceNames())
            } finally {
                driver.shutdown()
            }
        }
        model.writeText("changed")
        assertEquals(setOf(PIPER_LESSAC_VOICE_ID), eligibleLiveVoiceIds(packs, arm64, policy))
        assertNull(neuralStreamDriver(packs, spec.voiceId, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy))
    }

    @Test
    fun productionPolicyPinsMatchMeasuredP3Originals() {
        assertEquals(
            "4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f",
            DEFAULT_NEURAL_PACK_POLICY.piper.first().modelSha256,
        )
        assertEquals(
            "87c8ef66eae5473ed0cc0366b3964c736ca6c5f676c979522ea31234e47430b9",
            DEFAULT_NEURAL_PACK_POLICY.piper.first().tokensSha256,
        )
        assertEquals(
            "2174dbf67b58b7b50d7b65294f89c2c53c172834533519b853c579879a04cc22",
            DEFAULT_NEURAL_PACK_POLICY.kitten.modelSha256,
        )
        assertEquals(
            "934a4188addc7665dd3410256bb622169242357fbb99d840d9351209b486dabb",
            DEFAULT_NEURAL_PACK_POLICY.kitten.tokensSha256,
        )
        assertEquals(
            "d520519c4a3519d44fcfcd943ed0b1e3c5da5cee0eea501d922fac1a93cd24dc",
            DEFAULT_NEURAL_PACK_POLICY.kitten.voicesSha256,
        )
        assertEquals(8, DEFAULT_NEURAL_PACK_POLICY.kitten.maxSpeakers)
    }

    @Test
    fun rejectsMissingMixedAndUnmeasuredModelsBeforeNativeLoad() {
        val voice = PIPER_LESSAC_VOICE_ID
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(emptyList()))
        assertNull(neuralStreamDriver(emptyList(), voice, voice))
        val dir = folder.newFolder("unmeasured")
        File(dir, PIPER_TOKENS_FILENAME).writeText("token")
        File(dir, PIPER_ESPEAK_DIRNAME).apply { mkdirs() }.resolve("phontab").writeBytes(byteArrayOf(1))
        File(dir, "$PIPER_LESSAC_STEM.onnx").writeText("different model")
        val packs = ModelPacks.scan(listOf(dir))
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(packs))
        assertNull(neuralStreamDriver(packs, voice, voice))
        assertNull(neuralStreamDriver(packs, voice, "kitten:1"))
        File(dir, "model.fp32.onnx").writeText("different model")
        File(dir, KITTEN_VOICES_FILENAME).writeText("speakers")
        val kittenPacks = ModelPacks.scan(listOf(dir))
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(kittenPacks))
        assertNull(neuralStreamDriver(kittenPacks, "kitten:0", "kitten:1"))
    }

    @Test
    fun supportsLocalNeuralAcceptsArm64AndArmv7Only() {
        assertTrue(supportsLocalNeural(arm64))
        assertTrue(supportsLocalNeural(armv7))
        assertTrue(supportsLocalNeural(listOf("x86_64", "arm64-v8a")))
        assertTrue(supportsLocalNeural(listOf("x86", "armeabi-v7a")))
        assertFalse(supportsLocalNeural(listOf("x86_64")))
        assertFalse(supportsLocalNeural(listOf("x86")))
        assertFalse(supportsLocalNeural(listOf("x86_64", "x86")))
        assertFalse(supportsLocalNeural(listOf("riscv64")))
        assertFalse(supportsLocalNeural(listOf("armeabi")))
        assertFalse(supportsLocalNeural(listOf("")))
        assertFalse(supportsLocalNeural(emptyList()))
    }

    @Test
    fun processAbiResolutionHonorsAndroidBitnessAndHostJvm() {
        assertEquals(
            listOf("arm64-v8a"),
            resolveProcessNeuralAbis(
                sdkInt = 31,
                is64Bit = { true },
                abis64 = { arrayOf("arm64-v8a") },
                abis32 = { arrayOf("armeabi-v7a") },
                allAbis = { arrayOf("arm64-v8a", "armeabi-v7a") },
            ),
        )
        assertEquals(
            listOf("armeabi-v7a", "armeabi"),
            resolveProcessNeuralAbis(
                sdkInt = 24,
                is64Bit = { false },
                abis64 = { emptyArray() },
                abis32 = { arrayOf("armeabi-v7a", "armeabi") },
                allAbis = { arrayOf("armeabi-v7a", "armeabi") },
            ),
        )
        val x64With32BitArmBridge = resolveProcessNeuralAbis(
            sdkInt = 31,
            is64Bit = { true },
            abis64 = { arrayOf("x86_64") },
            abis32 = { arrayOf("x86", "armeabi-v7a") },
            allAbis = { arrayOf("x86_64", "x86", "armeabi-v7a") },
        )
        assertFalse(supportsLocalNeural(x64With32BitArmBridge))

        val x86ProcessOnArm64Host = resolveProcessNeuralAbis(
            sdkInt = 31,
            is64Bit = { false },
            abis64 = { arrayOf("x86_64", "arm64-v8a") },
            abis32 = { arrayOf("x86") },
            allAbis = { arrayOf("x86_64", "arm64-v8a", "x86") },
        )
        assertFalse(supportsLocalNeural(x86ProcessOnArm64Host))

        val fallback = resolveProcessNeuralAbis(
            sdkInt = 31,
            is64Bit = { throw RuntimeException("not mocked") },
            abis64 = { null },
            abis32 = { null },
            allAbis = { arrayOf("x86_64") },
        )
        assertFalse(supportsLocalNeural(fallback))

        val androidFailClosed = resolveProcessNeuralAbis(
            sdkInt = 31,
            is64Bit = { throw RuntimeException("not mocked") },
            abis64 = { null },
            abis32 = { null },
            allAbis = { null },
        )
        assertFalse(supportsLocalNeural(androidFailClosed))

        val hostJvm = resolveProcessNeuralAbis(
            sdkInt = 0,
            is64Bit = { throw RuntimeException("stub") },
            abis64 = { null },
            abis32 = { null },
            allAbis = { null },
        )
        assertTrue(supportsLocalNeural(hostJvm))
    }

    @Test
    fun unsupportedAbiRejectsVerifiedPacksWithoutHashing() {
        val piperDir = createPiperDir("abi-piper")
        val kittenDir = createKittenDir("abi-kitten")
        val policy = policyFor(piperDir, kittenDir)
        val packs = listOf(packOf(piperDir), packOf(kittenDir))

        for (badAbis in listOf(listOf("x86_64"), listOf("x86"), emptyList())) {
            val counts = mutableMapOf<String, Int>()
            val hasher = countingSha256(counts)
            assertEquals(emptySet<String>(), eligibleLiveVoiceIds(packs, badAbis, policy, hasher))
            assertNull(
                neuralStreamDriver(
                    packs,
                    PIPER_LESSAC_VOICE_ID,
                    PIPER_LESSAC_VOICE_ID,
                    abis = badAbis,
                    policy = policy,
                    sha256 = hasher,
                ),
            )
            assertNull(
                neuralStreamDriver(
                    packs,
                    "kitten:0",
                    "kitten:1",
                    abis = badAbis,
                    policy = policy,
                    sha256 = hasher,
                ),
            )
            assertTrue("expected zero hashes on unsupported ABI $badAbis", counts.isEmpty())
        }

        for (goodAbis in listOf(arm64, armv7)) {
            val eligible = eligibleLiveVoiceIds(packs, goodAbis, policy)
            assertTrue(PIPER_LESSAC_VOICE_ID in eligible)
            assertTrue("kitten:0" in eligible)
            val driver = neuralStreamDriver(
                packs,
                PIPER_LESSAC_VOICE_ID,
                PIPER_LESSAC_VOICE_ID,
                abis = goodAbis,
                policy = policy,
            )
            assertNotNull(driver)
            driver?.shutdown()
        }
    }

    @Test
    fun verifiedPacksExposeOnlyEligibleNeuralIdsAndHashEachFileOnce() {
        val piperDir = createPiperDir("good-piper", extraOnnxName = "en_US-amy-medium")
        val kittenDir = createKittenDir("good-kitten")
        val policy = policyFor(piperDir, kittenDir)
        val packs = listOf(packOf(piperDir), packOf(piperDir), packOf(kittenDir), packOf(kittenDir))

        val expectedKitten = (0 until 8).map(::kittenVoiceId).toSet()
        val expectedAll = setOf(PIPER_LESSAC_VOICE_ID) + expectedKitten

        val pickerCounts = mutableMapOf<String, Int>()
        val eligible = eligibleLiveVoiceIds(packs, arm64, policy, countingSha256(pickerCounts))
        assertEquals(expectedAll, eligible)
        assertFalse("piper:en_US-amy-medium" in eligible)
        assertTrue(eligible.none { it.startsWith("system:") })
        assertTrue(pickerCounts.values.all { it == 1 })
        assertEquals(5, pickerCounts.size)

        val piperCounts = mutableMapOf<String, Int>()
        val piperDriver = neuralStreamDriver(
            packs,
            PIPER_LESSAC_VOICE_ID,
            PIPER_LESSAC_VOICE_ID,
            abis = arm64,
            policy = policy,
            sha256 = countingSha256(piperCounts),
        )
        assertNotNull(piperDriver)
        try {
            assertEquals(setOf(PIPER_LESSAC_VOICE_ID), piperDriver!!.offlineVoiceNames())
        } finally {
            piperDriver?.shutdown()
        }
        assertEquals(2, piperCounts.size)
        assertTrue(piperCounts.values.all { it == 1 })

        val kittenCounts = mutableMapOf<String, Int>()
        val kittenDriver = neuralStreamDriver(
            packs,
            "kitten:0",
            "kitten:7",
            abis = arm64,
            policy = policy,
            sha256 = countingSha256(kittenCounts),
        )
        assertNotNull(kittenDriver)
        try {
            assertEquals(expectedKitten, kittenDriver!!.offlineVoiceNames())
        } finally {
            kittenDriver?.shutdown()
        }
        assertEquals(3, kittenCounts.size)
        assertTrue(kittenCounts.values.all { it == 1 })

        val rejectedCounts = mutableMapOf<String, Int>()
        val rejectedHasher = countingSha256(rejectedCounts)
        assertNull(
            neuralStreamDriver(
                packs,
                PIPER_LESSAC_VOICE_ID,
                "kitten:0",
                abis = arm64,
                policy = policy,
                sha256 = rejectedHasher,
            ),
        )
        assertNull(
            neuralStreamDriver(
                packs,
                PIPER_LESSAC_VOICE_ID,
                "piper:en_US-amy-medium",
                abis = arm64,
                policy = policy,
                sha256 = rejectedHasher,
            ),
        )
        assertNull(
            neuralStreamDriver(
                packs,
                "system:default",
                "system:default",
                abis = arm64,
                policy = policy,
                sha256 = rejectedHasher,
            ),
        )
        assertTrue(rejectedCounts.isEmpty())
    }

    @Test
    fun rejectsCorruptFilesAndMissingOrEmptyEspeakData() {
        val goodPiper = createPiperDir("ref-piper")
        val goodKitten = createKittenDir("ref-kitten")
        val policy = policyFor(goodPiper, goodKitten)

        // Piper corrupt tokens rejects before hashing model.
        val badPiperTokens = createPiperDir("piper-bad-tokens", tokensContent = "tampered")
        val piperTokenCounts = mutableMapOf<String, Int>()
        assertEquals(
            emptySet<String>(),
            eligibleLiveVoiceIds(listOf(packOf(badPiperTokens)), arm64, policy, countingSha256(piperTokenCounts)),
        )
        assertEquals(1, piperTokenCounts.size)
        assertNull(
            neuralStreamDriver(
                listOf(packOf(badPiperTokens)),
                PIPER_LESSAC_VOICE_ID,
                PIPER_LESSAC_VOICE_ID,
                abis = arm64,
                policy = policy,
            ),
        )

        // Piper corrupt model.
        val badPiperModel = createPiperDir("piper-bad-model", modelContent = "corrupt")
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(listOf(packOf(badPiperModel)), arm64, policy))
        assertNull(
            neuralStreamDriver(
                listOf(packOf(badPiperModel)),
                PIPER_LESSAC_VOICE_ID,
                PIPER_LESSAC_VOICE_ID,
                abis = arm64,
                policy = policy,
            ),
        )

        // Piper missing, file, empty dir, and 0-byte-only espeak-ng-data.
        val missingEspeak = createPiperDir("piper-no-espeak", espeakFileContent = null)
        val fileEspeak = createPiperDir("piper-file-espeak", espeakFileContent = null, espeakAsFile = true)
        val emptyEspeak = createPiperDir("piper-empty-espeak", espeakFileContent = ByteArray(0))
        val zeroByteEspeak = createPiperDir("piper-zero-espeak", espeakFileContent = ByteArray(0)).also { dir ->
            File(dir, "$PIPER_ESPEAK_DIRNAME/lang").mkdirs()
            File(dir, "$PIPER_ESPEAK_DIRNAME/lang/empty").writeBytes(ByteArray(0))
        }
        for (dir in listOf(missingEspeak, fileEspeak, emptyEspeak, zeroByteEspeak)) {
            val counts = mutableMapOf<String, Int>()
            assertEquals(
                emptySet<String>(),
                eligibleLiveVoiceIds(listOf(packOf(dir)), arm64, policy, countingSha256(counts)),
            )
            assertTrue("expected zero hashes when espeak invalid for ${dir.name}", counts.isEmpty())
            assertNull(
                neuralStreamDriver(
                    listOf(packOf(dir)),
                    PIPER_LESSAC_VOICE_ID,
                    PIPER_LESSAC_VOICE_ID,
                    abis = arm64,
                    policy = policy,
                ),
            )
        }

        // Nested non-empty espeak file is accepted.
        val nestedEspeak = createPiperDir("piper-nested-espeak", espeakFileContent = ByteArray(0)).also { dir ->
            File(dir, "$PIPER_ESPEAK_DIRNAME/lang").mkdirs()
            File(dir, "$PIPER_ESPEAK_DIRNAME/lang/en").writeBytes(byteArrayOf(9))
        }
        assertEquals(
            setOf(PIPER_LESSAC_VOICE_ID),
            eligibleLiveVoiceIds(listOf(packOf(nestedEspeak)), arm64, policy),
        )

        // Kitten corrupt tokens skips voices.bin and model hashing.
        val badKittenTokens = createKittenDir("kitten-bad-tokens", tokensContent = "tampered")
        val kTokenCounts = mutableMapOf<String, Int>()
        assertEquals(
            emptySet<String>(),
            eligibleLiveVoiceIds(listOf(packOf(badKittenTokens)), arm64, policy, countingSha256(kTokenCounts)),
        )
        assertEquals(1, kTokenCounts.size)

        // Kitten corrupt voices.bin skips model hashing.
        val badKittenVoices = createKittenDir("kitten-bad-voices", voicesContent = "tampered")
        val kVoicesCounts = mutableMapOf<String, Int>()
        assertEquals(
            emptySet<String>(),
            eligibleLiveVoiceIds(listOf(packOf(badKittenVoices)), arm64, policy, countingSha256(kVoicesCounts)),
        )
        assertEquals(2, kVoicesCounts.size)
        assertNull(
            neuralStreamDriver(
                listOf(packOf(badKittenVoices)),
                "kitten:0",
                "kitten:1",
                abis = arm64,
                policy = policy,
            ),
        )

        // Kitten corrupt model and empty/missing espeak-ng-data.
        val badKittenModel = createKittenDir("kitten-bad-model", modelContent = "corrupt")
        val emptyKittenEspeak = createKittenDir("kitten-empty-espeak", espeakFileContent = ByteArray(0))
        val missingKittenEspeak = createKittenDir("kitten-no-espeak", espeakFileContent = null)
        for (dir in listOf(badKittenModel, emptyKittenEspeak, missingKittenEspeak)) {
            assertEquals(emptySet<String>(), eligibleLiveVoiceIds(listOf(packOf(dir)), arm64, policy))
            assertNull(
                neuralStreamDriver(
                    listOf(packOf(dir)),
                    "kitten:0",
                    "kitten:1",
                    abis = arm64,
                    policy = policy,
                ),
            )
        }
    }

    @Test
    fun kittenSpeakerBoundsHonorPackJsonAndRejectOutOfBounds() {
        val defaultKitten = createKittenDir("kitten-default")
        val policy = policyFor(kittenDir = defaultKitten)
        val defaultPacks = listOf(packOf(defaultKitten))
        assertEquals((0 until 8).map(::kittenVoiceId).toSet(), eligibleLiveVoiceIds(defaultPacks, arm64, policy))

        val oobCounts = mutableMapOf<String, Int>()
        val oobHasher = countingSha256(oobCounts)
        for (bad in listOf("kitten:8", "kitten:99", "kitten:-1", "kitten:00", "kitten:+0", "kitten:abc", "kitten:")) {
            assertNull(
                neuralStreamDriver(
                    defaultPacks,
                    "kitten:0",
                    bad,
                    abis = arm64,
                    policy = policy,
                    sha256 = oobHasher,
                ),
            )
            assertNull(
                neuralStreamDriver(
                    defaultPacks,
                    bad,
                    "kitten:0",
                    abis = arm64,
                    policy = policy,
                    sha256 = oobHasher,
                ),
            )
        }
        assertTrue("out-of-bounds Kitten IDs must reject without hashing", oobCounts.isEmpty())

        // Reduced speaker count in pack.json.
        val threeSpeakerDir = createKittenDir("kitten-3", packJson = """{"speakers": 3}""")
        val threePacks = listOf(packOf(threeSpeakerDir))
        assertEquals(setOf("kitten:0", "kitten:1", "kitten:2"), eligibleLiveVoiceIds(threePacks, arm64, policy))
        val threeOobCounts = mutableMapOf<String, Int>()
        assertNull(
            neuralStreamDriver(
                threePacks,
                "kitten:0",
                "kitten:3",
                abis = arm64,
                policy = policy,
                sha256 = countingSha256(threeOobCounts),
            ),
        )
        assertTrue(threeOobCounts.isEmpty())
        val threeDriver = neuralStreamDriver(threePacks, "kitten:0", "kitten:2", abis = arm64, policy = policy)
        assertNotNull(threeDriver)
        try {
            assertEquals(setOf("kitten:0", "kitten:1", "kitten:2"), threeDriver!!.offlineVoiceNames())
        } finally {
            threeDriver?.shutdown()
        }

        // Over-declared pack.json (> 8 speakers) caps to actual 8 speakers and rejects >= 8.
        val overDeclaredDir = createKittenDir("kitten-12", packJson = """{"speakers": 12}""")
        val overPacks = listOf(packOf(overDeclaredDir))
        val expectedActual = (0 until 8).map(::kittenVoiceId).toSet()
        assertEquals(expectedActual, eligibleLiveVoiceIds(overPacks, arm64, policy))
        assertNull(neuralStreamDriver(overPacks, "kitten:0", "kitten:8", abis = arm64, policy = policy))
        val overDriver = neuralStreamDriver(overPacks, "kitten:0", "kitten:7", abis = arm64, policy = policy)
        assertNotNull(overDriver)
        try {
            assertEquals(expectedActual, overDriver!!.offlineVoiceNames())
        } finally {
            overDriver?.shutdown()
        }
    }

    @Test
    fun rejectsMalformedPacksAndVoiceIdentifiers() {
        val goodPiper = createPiperDir("malformed-ref-piper")
        val policy = policyFor(piperDir = goodPiper)
        val traversalChild = File(goodPiper, "child").apply {
            mkdirs()
            File(this, PIPER_TOKENS_FILENAME).writeText("piper-tokens")
            File(this, PIPER_ESPEAK_DIRNAME).apply { mkdirs() }.resolve("phontab").writeBytes(byteArrayOf(1))
        }
        val regularFile = folder.newFile("not-a-dir.onnx")
        val malformedPacks = listOf(
            ModelPack(label = "", dirPath = "", voices = listOf(PIPER_LESSAC_STEM), bytesTotal = 0L),
            ModelPack(label = "blank", dirPath = "   ", voices = listOf(PIPER_LESSAC_STEM), bytesTotal = 0L),
            ModelPack(
                label = "missing",
                dirPath = File(folder.root, "does-not-exist").absolutePath,
                voices = listOf(PIPER_LESSAC_STEM),
                bytesTotal = 0L,
            ),
            ModelPack(
                label = "file",
                dirPath = regularFile.absolutePath,
                voices = listOf(PIPER_LESSAC_STEM),
                bytesTotal = 0L,
            ),
            ModelPack(
                label = "traversal",
                dirPath = traversalChild.absolutePath,
                voices = listOf("", "../$PIPER_LESSAC_STEM"),
                bytesTotal = 0L,
            ),
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(malformedPacks, arm64, policy))
        assertNull(
            neuralStreamDriver(
                malformedPacks,
                PIPER_LESSAC_VOICE_ID,
                PIPER_LESSAC_VOICE_ID,
                abis = arm64,
                policy = policy,
            ),
        )
        for (badVoice in listOf("", "   ", "lessac", "piper:", "kitten:", "kitten: 0", "kitten:999999999999999999")) {
            assertNull(neuralStreamDriver(malformedPacks, badVoice, badVoice, abis = arm64, policy = policy))
        }
    }

    @Test
    fun removalInvalidatesPreviouslyDiscoveredPacks() {
        val piperDir = createPiperDir("removable-piper")
        val kittenDir = createKittenDir("removable-kitten")
        val policy = policyFor(piperDir, kittenDir)
        val packs = listOf(packOf(piperDir), packOf(kittenDir))

        assertTrue(PIPER_LESSAC_VOICE_ID in eligibleLiveVoiceIds(packs, arm64, policy))
        assertTrue("kitten:0" in eligibleLiveVoiceIds(packs, arm64, policy))

        // Removing Piper tokens invalidates Piper while Kitten remains eligible.
        assertTrue(File(piperDir, PIPER_TOKENS_FILENAME).delete())
        assertFalse(PIPER_LESSAC_VOICE_ID in eligibleLiveVoiceIds(packs, arm64, policy))
        assertNull(neuralStreamDriver(packs, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy))
        assertTrue("kitten:0" in eligibleLiveVoiceIds(packs, arm64, policy))

        // Restoring Piper tokens and emptying espeak-ng-data invalidates Piper.
        File(piperDir, PIPER_TOKENS_FILENAME).writeText("piper-tokens")
        assertTrue(PIPER_LESSAC_VOICE_ID in eligibleLiveVoiceIds(packs, arm64, policy))
        assertTrue(File(piperDir, "$PIPER_ESPEAK_DIRNAME/phontab").delete())
        assertFalse(PIPER_LESSAC_VOICE_ID in eligibleLiveVoiceIds(packs, arm64, policy))
        assertNull(neuralStreamDriver(packs, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy))

        // Removing Kitten voices.bin invalidates Kitten.
        assertTrue(File(kittenDir, KITTEN_VOICES_FILENAME).delete())
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(packs, arm64, policy))
        assertNull(neuralStreamDriver(packs, "kitten:0", "kitten:1", abis = arm64, policy = policy))
    }

    @Test
    fun identicalSelectedModelParityBetweenPickerAndPlayback() {
        val goodPiper = createPiperDir("parity-piper-good")
        val badPiper = createPiperDir("parity-piper-bad", modelContent = "unverified-piper")
        val emptyEspeakPiper = createPiperDir("parity-piper-empty-espeak", espeakFileContent = ByteArray(0))
        val incompletePiper = createPiperDir("parity-piper-incomplete", tokensContent = null)
        val kittenMarkedPiper = createPiperDir("parity-piper-kitten-marker", extraMarkerFile = KITTEN_VOICES_FILENAME)

        val goodKitten = createKittenDir("parity-kitten-good")
        val badKitten = createKittenDir("parity-kitten-bad", modelContent = "unverified-kitten")
        val emptyEspeakKitten = createKittenDir("parity-kitten-empty-espeak", espeakFileContent = ByteArray(0))
        val incompleteKitten = createKittenDir("parity-kitten-incomplete", voicesContent = null)
        val multiModelKitten = createKittenDir("parity-kitten-multi", extraModelName = "model.a.onnx")

        val policy = policyFor(goodPiper, goodKitten)

        // Piper uses last complete pack (matching SherpaPiperEngine.complete.toMap()).
        val shadowedPiper = listOf(packOf(goodPiper), packOf(badPiper))
        assertEquals(
            File(badPiper, "$PIPER_LESSAC_STEM.onnx").absolutePath,
            SherpaPiperEngine(shadowedPiper).modelFor(PIPER_LESSAC_STEM)?.absolutePath,
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(shadowedPiper, arm64, policy))
        assertNull(neuralStreamDriver(shadowedPiper, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy))

        val laterGoodPiper = listOf(packOf(badPiper), packOf(goodPiper))
        assertEquals(
            File(goodPiper, "$PIPER_LESSAC_STEM.onnx").absolutePath,
            SherpaPiperEngine(laterGoodPiper).modelFor(PIPER_LESSAC_STEM)?.absolutePath,
        )
        assertEquals(setOf(PIPER_LESSAC_VOICE_ID), eligibleLiveVoiceIds(laterGoodPiper, arm64, policy))
        val laterDriver = neuralStreamDriver(laterGoodPiper, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy)
        assertNotNull(laterDriver)
        laterDriver?.shutdown()

        // Empty-espeak later Piper pack still shadows in SherpaPiperEngine -> both reject.
        val shadowedByEmptyEspeak = listOf(packOf(goodPiper), packOf(emptyEspeakPiper))
        assertEquals(
            File(emptyEspeakPiper, "$PIPER_LESSAC_STEM.onnx").absolutePath,
            SherpaPiperEngine(shadowedByEmptyEspeak).modelFor(PIPER_LESSAC_STEM)?.absolutePath,
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(shadowedByEmptyEspeak, arm64, policy))
        assertNull(neuralStreamDriver(shadowedByEmptyEspeak, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy))

        // Incomplete or Kitten-marked later Piper folders are skipped by SherpaPiperEngine -> both accept earlier good pack.
        for (trailing in listOf(incompletePiper, kittenMarkedPiper)) {
            val packs = listOf(packOf(goodPiper), packOf(trailing))
            assertEquals(
                File(goodPiper, "$PIPER_LESSAC_STEM.onnx").absolutePath,
                SherpaPiperEngine(packs).modelFor(PIPER_LESSAC_STEM)?.absolutePath,
            )
            assertEquals(setOf(PIPER_LESSAC_VOICE_ID), eligibleLiveVoiceIds(packs, arm64, policy))
            val driver = neuralStreamDriver(packs, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID, abis = arm64, policy = policy)
            assertNotNull(driver)
            driver?.shutdown()
        }

        // Kitten uses first complete pack (matching SherpaKittenEngine.pack).
        val shadowedKitten = listOf(packOf(badKitten), packOf(goodKitten))
        assertEquals(
            File(badKitten, "model.fp32.onnx").absolutePath,
            SherpaKittenEngine(shadowedKitten).pack?.model?.absolutePath,
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(shadowedKitten, arm64, policy))
        assertNull(neuralStreamDriver(shadowedKitten, "kitten:0", "kitten:1", abis = arm64, policy = policy))

        val firstGoodKitten = listOf(packOf(goodKitten), packOf(badKitten))
        assertEquals(
            File(goodKitten, "model.fp32.onnx").absolutePath,
            SherpaKittenEngine(firstGoodKitten).pack?.model?.absolutePath,
        )
        assertEquals((0 until 8).map(::kittenVoiceId).toSet(), eligibleLiveVoiceIds(firstGoodKitten, arm64, policy))
        val firstDriver = neuralStreamDriver(firstGoodKitten, "kitten:0", "kitten:1", abis = arm64, policy = policy)
        assertNotNull(firstDriver)
        firstDriver?.shutdown()

        // Empty-espeak first Kitten pack shadows later good pack in SherpaKittenEngine -> both reject.
        val emptyFirstKitten = listOf(packOf(emptyEspeakKitten), packOf(goodKitten))
        assertEquals(
            File(emptyEspeakKitten, "model.fp32.onnx").absolutePath,
            SherpaKittenEngine(emptyFirstKitten).pack?.model?.absolutePath,
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(emptyFirstKitten, arm64, policy))
        assertNull(neuralStreamDriver(emptyFirstKitten, "kitten:0", "kitten:1", abis = arm64, policy = policy))

        // Incomplete first Kitten pack is skipped by SherpaKittenEngine -> both accept later good pack.
        val skippedFirstKitten = listOf(packOf(incompleteKitten), packOf(goodKitten))
        assertEquals(
            File(goodKitten, "model.fp32.onnx").absolutePath,
            SherpaKittenEngine(skippedFirstKitten).pack?.model?.absolutePath,
        )
        assertEquals((0 until 8).map(::kittenVoiceId).toSet(), eligibleLiveVoiceIds(skippedFirstKitten, arm64, policy))
        val skippedDriver = neuralStreamDriver(skippedFirstKitten, "kitten:0", "kitten:1", abis = arm64, policy = policy)
        assertNotNull(skippedDriver)
        skippedDriver?.shutdown()

        // Multiple model*.onnx files in one Kitten dir: sorted-first model.a.onnx is selected and rejected.
        val multiPacks = listOf(packOf(multiModelKitten))
        assertEquals(
            File(multiModelKitten, "model.a.onnx").absolutePath,
            SherpaKittenEngine(multiPacks).pack?.model?.absolutePath,
        )
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(multiPacks, arm64, policy))
        assertNull(neuralStreamDriver(multiPacks, "kitten:0", "kitten:1", abis = arm64, policy = policy))
    }
}

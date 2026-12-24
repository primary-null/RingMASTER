package local.ringleader.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.opentest4j.TestAbortedException

class AiSharingStoreTest {
    private val pinA = "a".repeat(64)
    private val pveId = UUID.fromString("11111111-1111-1111-1111-111111111111").toString()
    private val pdmId = UUID.fromString("22222222-2222-2222-2222-222222222222").toString()

    @Test fun missingFileMeansNothingIsShared() = inTempDir { dir ->
        val store = AiSharingStore(AiSharingStore.inDirectory(dir))
        assertEquals(AiSharingDocument(enabled = false, connections = emptyList()), store.load())
        assertNull(store.blockedReason)
    }

    @Test fun roundTripSavesAtomicallyOwnerOnlyAndNeverWritesSecrets() = inTempDir { dir ->
        val file = AiSharingStore.inDirectory(dir)
        val store = AiSharingStore(file)
        val doc = AiSharingDocument(
            enabled = true,
            connections = listOf(
                SharedConnection(pveId, "ai-reader@pve!mcp", DIRECT_PVE_KIND, "https://pve.example.test:8006", pinA, "ops@pve!desk"),
                SharedConnection(pdmId, "ai-audit@pam!mcp", PDM_KIND, "https://pdm.example.test:8443", null, "ops@pam!desk"),
            ),
        )
        store.save(doc)
        assertNull(store.blockedReason)
        assertEquals(doc, AiSharingStore(file).load())
        assertPrivateFile(file)
        val remnants = Files.list(dir).use { stream -> stream.filter { it.fileName.toString().startsWith(".ai-sharing-") }.toList() }
        assertTrue(remnants.isEmpty(), "Atomic move must leave no temporary files")
        val raw = Files.readString(file)
        assertFalse("secret" in raw.lowercase())
    }

    @Test fun corruptMalformedAndUnsupportedFilesMeanNothingSharedAndStayUntouched() = inTempDir { dir ->
        val origin = "https://pve.example.test:8006"
        val badPayloads = listOf(
            "{not valid json",
            """{"version":1,"enabled":true,"connections":[],"secret":"never"}""",
            """{"version":"1","enabled":true,"connections":[]}""",
            """{"version":0,"enabled":true,"connections":[]}""",
            """{"version":1,"enabled":"true","connections":[]}""",
            """{"version":1,"enabled":true,"enabled":false,"connections":[]}""",
            """{"version":1,"enabled":true,"connections":[{"profileId":"$pveId","aiTokenId":"ai@pve!mcp",""" +
                """"kind":"directPVE","origin":"$origin","profileTokenId":"ai@pve!mcp"}]}""",
            """{"version":1,"enabled":true,"connections":[{"profileId":"$pveId","aiTokenId":"ai@pve!mcp",""" +
                """"kind":"directPVE","origin":"$origin","profileTokenId":"root@pam"}]}""",
            """{"version":1,"enabled":true,"connections":[{"profileId":"$pveId","aiTokenId":"ai@pve!mcp",""" +
                """"kind":"directPVE","origin":"$origin","profileTokenId":"ops@pve!desk","sha256Pin":"not-a-pin"}]}""",
            """{"version":1,"enabled":true,"connections":[{"profileId":"$pveId","aiTokenId":"ai@pve!mcp",""" +
                """"kind":"directPVE","origin":"$origin","profileTokenId":"ops@pve!desk","extra":"bad"}]}""",
        )
        for ((index, payload) in badPayloads.withIndex()) {
            val file = dir.resolve("case-$index.json")
            Files.writeString(file, payload)
            val store = AiSharingStore(file)
            assertEquals(AiSharingDocument(), store.load(), "case $index")
            assertNotNull(store.blockedReason, "case $index")
            assertFailsWith<IllegalStateException> { store.save(AiSharingDocument(enabled = true)) }
            assertEquals(payload, Files.readString(file), "case $index must be left untouched")
        }

        val badUtf8 = dir.resolve("bad-utf8.json")
        Files.write(badUtf8, byteArrayOf(0xc3.toByte(), 0x28))
        val utf8Store = AiSharingStore(badUtf8)
        assertEquals(AiSharingDocument(), utf8Store.load())
        assertNotNull(utf8Store.blockedReason)
    }

    @Test fun oversizedFileIsBlockedAndLeftUntouched() = inTempDir { dir ->
        val file = AiSharingStore.inDirectory(dir)
        val huge = " ".repeat(AiSharingStore.MAX_BYTES + 10)
        Files.writeString(file, huge)
        val store = AiSharingStore(file)
        assertEquals(AiSharingDocument(), store.load())
        assertNotNull(store.blockedReason)
        assertFailsWith<IllegalStateException> { store.save(AiSharingDocument(enabled = true)) }
        assertEquals(huge.length.toLong(), Files.size(file))
    }

    @Test fun newerVersionIsBlockedAndLeftUntouched() = inTempDir { dir ->
        val file = AiSharingStore.inDirectory(dir)
        val future = """{"version":2,"enabled":true,"connections":[],"futureField":123}"""
        Files.writeString(file, future)
        val store = AiSharingStore(file)
        assertEquals(AiSharingDocument(), store.load())
        assertTrue(store.blockedReason.orEmpty().contains("newer RingMASTER"))
        assertFailsWith<IllegalStateException> { store.save(AiSharingDocument(enabled = false)) }
        assertEquals(future, Files.readString(file))
    }

    @Test fun symlinkedFileAndDirectoryAreRefusedAndTargetsStayUntouched() = inTempDir { dir ->
        val targetFile = dir.resolve("target.json")
        val original = """{"version":1,"enabled":true,"connections":[]}"""
        Files.writeString(targetFile, original)
        val linkedFile = symlink(dir.resolve(AI_SHARING_FILE), targetFile)

        val fileStore = AiSharingStore(linkedFile)
        assertEquals(AiSharingDocument(), fileStore.load())
        assertNotNull(fileStore.blockedReason)
        assertFailsWith<IllegalStateException> { fileStore.save(AiSharingDocument(enabled = false)) }
        assertEquals(original, Files.readString(targetFile))

        val targetDir = Files.createDirectory(dir.resolve("real-dir"))
        Files.writeString(targetDir.resolve(AI_SHARING_FILE), original)
        val linkedDir = symlink(dir.resolve("link-dir"), targetDir)
        val dirStore = AiSharingStore(linkedDir.resolve(AI_SHARING_FILE))
        assertEquals(AiSharingDocument(), dirStore.load())
        assertNotNull(dirStore.blockedReason)
        assertFailsWith<IllegalStateException> { dirStore.save(AiSharingDocument(enabled = false)) }
        assertEquals(original, Files.readString(targetDir.resolve(AI_SHARING_FILE)))
    }

    @Test fun vaultWrapperUsesDedicatedKeyPrefix() {
        val entries = mutableMapOf<String, String>()
        val fake = object : SecretVault {
            override val name = "Fake Safe"
            override fun status(): VaultStatus = VaultStatus.Available
            override fun store(profileId: String, login: String, label: String, secret: CharArray) {
                entries[profileId] = secret.concatToString()
            }
            override fun read(profileId: String): CharArray? = entries[profileId]?.toCharArray()
            override fun forget(profileId: String) { entries.remove(profileId) }
            override fun forgetAll() { entries.clear() }
        }
        val profile = ConnectionProfile(pveId, "Lab PVE", DIRECT_PVE_KIND, "https://pve.example.test:8006", "ops@pve!desk", pinA)
        fake.store(profile.id, profile.tokenId, "Login", "login-secret".toCharArray())
        val aiVault = AiTokenVault(fake)
        aiVault.store(profile, "ai@pve!mcp", "ai-secret".toCharArray())
        assertEquals("login-secret", fake.read(profile.id)?.concatToString())
        assertEquals("ai-secret", aiVault.read(profile.id)?.concatToString())
        assertTrue(aiVault.key(profile.id).startsWith(AiTokenVault.KEY_PREFIX))
        aiVault.forget(profile.id)
        assertNull(aiVault.read(profile.id))
        assertEquals("login-secret", fake.read(profile.id)?.concatToString())
    }

    private fun assertPrivateFile(file: Path) {
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))
        } else {
            val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java, NOFOLLOW_LINKS).acl
            val entry = acl.single()
            val owner = Files.getOwner(file, NOFOLLOW_LINKS)
            val expected = if (owner is GroupPrincipal) {
                file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            } else owner
            assertEquals(expected, entry.principal())
            assertEquals(AclEntryType.ALLOW, entry.type())
        }
    }

    private fun symlink(link: Path, target: Path): Path = try {
        Files.createSymbolicLink(link, target)
    } catch (failure: IOException) {
        throw TestAbortedException("This filesystem or account cannot create symlinks", failure)
    } catch (failure: UnsupportedOperationException) {
        throw TestAbortedException("This filesystem does not support symlinks", failure)
    }

    @OptIn(ExperimentalPathApi::class)
    private fun inTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("rm-ai-store")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}

package local.health.checks

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLException
import org.junit.Assert.assertThrows
import org.junit.Test

class PairTrialTest {
    companion object {
        internal val wrist by lazy { syntheticIdentity() }
        internal val handset by lazy { syntheticIdentity() }
        internal val stranger by lazy { syntheticIdentity() }

        // All three have the same display name, but independent key pairs.
        // Only the JDK keytool child receives the random password, never a command argument.
        private fun syntheticIdentity(): Identity {
            val dir = Files.createTempDirectory("ph-test-")
            val path = dir.resolve("fixture.p12")
            val secret = Base64.getEncoder().encodeToString(SecureRandom().generateSeed(32)).toCharArray()
            try {
                val tool = Path.of(System.getProperty("java.home"), "bin", "keytool")
                val builder = ProcessBuilder(
                    tool.toString(), "-genkeypair", "-alias", "fixture", "-dname", "CN=Synthetic",
                    "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "1",
                    "-ext", "KU=digitalSignature", "-ext", "EKU=clientAuth,serverAuth",
                    "-storetype", "PKCS12", "-keystore", path.toString(),
                    "-storepass:env", "PH_TRIAL_PASSWORD", "-noprompt"
                )
                builder.environment()["PH_TRIAL_PASSWORD"] = String(secret)
                val child = builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                try {
                    check(child.waitFor(20, TimeUnit.SECONDS) && child.exitValue() == 0)
                } finally {
                    if (child.isAlive) child.destroyForcibly().waitFor()
                }
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(path).use { keys.load(it, secret) }
                val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                factory.init(keys, secret)
                return Identity(keys.getCertificate("fixture") as X509Certificate, factory.keyManagers)
            } finally {
                secret.fill('\u0000')
                Files.deleteIfExists(path)
                Files.deleteIfExists(dir)
            }
        }
    }

    private val watch = Binding(wrist).apply { confirm(handset.certificate) }
    private val phone = Binding(handset).apply { confirm(wrist.certificate) }

    @Test fun onlyConfirmedPairCanExchangeSyntheticMarkers() {
        val trial = PairTrial(watch, phone)
        assertThrows(IllegalStateException::class.java) { trial.ping() }
        trial.authenticate()
        trial.ping()
    }

    @Test fun missingApprovalOnEitherSideBlocksSession() {
        assertThrows(IllegalStateException::class.java) { PairTrial(Binding(wrist), phone) }
        assertThrows(IllegalStateException::class.java) { PairTrial(watch, Binding(handset)) }
    }

    @Test fun thirdWatchCannotAuthenticateEvenWithSameName() {
        val other = Binding(stranger).apply { confirm(handset.certificate) }
        val trial = PairTrial(other, phone)
        assertThrows(SSLException::class.java) { trial.authenticate() }
        assertThrows(IllegalStateException::class.java) { trial.ping() }
    }

    @Test fun thirdPhoneCannotAuthenticateEvenWithSameName() {
        val other = Binding(stranger).apply { confirm(wrist.certificate) }
        val trial = PairTrial(watch, other)
        assertThrows(SSLException::class.java) { trial.authenticate() }
        assertThrows(IllegalStateException::class.java) { trial.ping() }
    }

    @Test fun replacementRequiresRevocationAndFreshSession() {
        val trial = PairTrial(watch, phone)
        trial.authenticate()
        assertThrows(IllegalStateException::class.java) { phone.confirm(stranger.certificate) }
        phone.revoke()
        assertThrows(IllegalStateException::class.java) { trial.ping() }
        phone.confirm(wrist.certificate)
        assertThrows(IllegalStateException::class.java) { trial.ping() }
        PairTrial(watch, phone).apply { authenticate(); ping() }
    }

    @Test fun sameCertificateCannotBeBothEnds() {
        assertThrows(IllegalArgumentException::class.java) { Binding(handset).confirm(handset.certificate) }
    }
}

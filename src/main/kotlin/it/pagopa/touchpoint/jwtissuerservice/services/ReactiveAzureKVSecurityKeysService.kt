package it.pagopa.touchpoint.jwtissuerservice.services

import com.azure.security.keyvault.certificates.CertificateAsyncClient
import com.azure.security.keyvault.certificates.models.CertificateProperties
import com.azure.security.keyvault.certificates.models.KeyVaultCertificate
import com.azure.security.keyvault.secrets.SecretAsyncClient
import com.azure.security.keyvault.secrets.models.KeyVaultSecret
import it.pagopa.touchpoint.jwtissuerservice.config.properties.AzureSecretConfigProperties
import it.pagopa.touchpoint.jwtissuerservice.exceptions.RestApiException
import it.pagopa.touchpoint.jwtissuerservice.mdcutilities.LogTracingUtils
import it.pagopa.touchpoint.jwtissuerservice.models.PrivateKeyWithKid
import it.pagopa.touchpoint.jwtissuerservice.models.PublicKeyWithKid
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.OffsetDateTime
import java.util.*
import org.slf4j.LoggerFactory
import org.springframework.cache.annotation.Cacheable
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@Component
class ReactiveAzureKVSecurityKeysService(
    private val secretClient: SecretAsyncClient,
    private val certClient: CertificateAsyncClient,
    private val azureSecretConfig: AzureSecretConfigProperties,
) : IReactiveSecurityKeysService {
    private val keystore = KeyStore.getInstance("PKCS12")
    private val certFactory = CertificateFactory.getInstance("X.509")
    private val logger = LoggerFactory.getLogger(javaClass)

    fun getSecret(): Mono<KeyVaultSecret> {
        return secretClient
            .getSecret(azureSecretConfig.name)
            .doOnNext { secret ->
                LogTracingUtils.loggerTracingUtils()
                    .dependency(LogTracingUtils.AZURE_KEY_VAULT_DEPENDENCY)
                    .details(
                        mapOf(
                            "name" to secret.name,
                            "version" to secret.properties?.version,
                            "enabled" to secret.properties?.isEnabled?.toString(),
                            "expires_on" to secret.properties?.expiresOn?.toString(),
                            "not_before" to secret.properties?.notBefore?.toString(),
                        )
                    )
                    .success()
                    .logInfo(logger, "Retrieved Secret")
            }
            .filter { secret ->
                secret.properties?.isEnabled == true &&
                    secret.properties?.expiresOn?.isAfter(OffsetDateTime.now()) == true
            }
            .switchIfEmpty(
                Mono.error(
                    RestApiException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Unable to retrieve secret",
                        "KeyVault secret not found, not valid or expired",
                    )
                )
            )
    }

    fun getCerts(): Flux<KeyVaultCertificate> {
        return certClient
            // retrieve all certs metadata such as expiration
            .listPropertiesOfCertificateVersions(azureSecretConfig.name)
            .doOnNext {
                LogTracingUtils.loggerTracingUtils()
                    .dependency(LogTracingUtils.AZURE_KEY_VAULT_DEPENDENCY)
                    .details(
                        mapOf(
                            "name" to it.name,
                            "version" to it.version,
                            "enabled" to it.isEnabled?.toString(),
                            "expires_on" to it.expiresOn?.toString(),
                            "not_before" to it.notBefore?.toString(),
                        )
                    )
                    .success()
                    .logInfo(logger, "Retrieved Certificate Properties")
            }
            // filter for only valid certs (enabled and not expired)
            .filter {
                it.isEnabled && (it.expiresOn == null || it.expiresOn.isAfter(OffsetDateTime.now()))
            }
            .collectSortedList(
                compareByDescending<CertificateProperties> { it.expiresOn ?: OffsetDateTime.MIN }
            )
            .flatMapMany { Flux.fromIterable(it.take(3)) }
            /*
             * retrieve certificate version to get actual cert data (pub key, etc), retrieving the latest 3 valid certs
             * ordered by expiration date. we will always have 1 valid certs at any moment with a second one that will be created
             * during key rotation and create an overlap period where both certs are valid. Taken 3 here to handle the manual rotation edge case
             * that can lead to 3 certificates versions to be valid at the same time if done during automatic certification rotation period.
             * Service must return both of it to be sure to handle on flight tokens signed with the old key.
             * token signature is done always with latest valid secret, see SecretAsyncClient.getSecret(azureSecretConfig.name) in getSecret() method.
             */
            .concatMap {
                certClient
                    .getCertificateVersion(azureSecretConfig.name, it.version)
                    .doOnNext { cert ->
                        LogTracingUtils.loggerTracingUtils()
                            .dependency(LogTracingUtils.AZURE_KEY_VAULT_DEPENDENCY)
                            .details(
                                mapOf("name" to cert.name, "version" to cert.properties?.version)
                            )
                            .success()
                            .logInfo(logger, "Retrieved Certificate Version")
                    }
                    .onErrorResume { exception ->
                        LogTracingUtils.loggerTracingUtils()
                            .failure()
                            .logError(logger, exception, "Failed to retrieve certificate version")
                        Mono.empty()
                    }
            }
    }

    fun getKeyStore(): Mono<KeyStore> {
        return this.getSecret().map {
            val decodedPfx = Base64.getDecoder().decode(it.value)
            keystore.load(
                ByteArrayInputStream(decodedPfx),
                azureSecretConfig.password.toCharArray(),
            )
            keystore
        }
    }

    @Cacheable("keyStore", key = "'privateKey'")
    override fun getPrivate(): Mono<PrivateKeyWithKid> {
        return this.getKeyStore().map {
            val alias = it.aliases().nextElement()
            PrivateKeyWithKid(
                getKid(it.getCertificate(alias).encoded),
                it.getKey(alias, azureSecretConfig.password.toCharArray()) as PrivateKey,
            )
        }
    }

    override fun getPublic(): Flux<PublicKeyWithKid> {
        return this.getCerts().map {
            val x509Cert: X509Certificate =
                certFactory.generateCertificate(ByteArrayInputStream(it.cer)) as X509Certificate
            PublicKeyWithKid(getKid(it.cer), x509Cert.publicKey)
        }
    }

    private fun getKid(encodedCert: ByteArray): String {
        // Compute SHA-256 hash
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(encodedCert)
        // Convert to Base64 URL-encoded string
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
    }
}

package it.pagopa.touchpoint.jwtissuerservice.utils

import com.azure.core.http.HttpHeaderName
import com.azure.core.http.HttpHeaders
import com.azure.core.http.HttpMethod
import com.azure.core.http.HttpRequest
import com.azure.core.http.rest.PagedFlux
import com.azure.core.http.rest.PagedResponse
import com.azure.core.http.rest.PagedResponseBase
import com.azure.security.keyvault.certificates.models.CertificateProperties
import java.util.stream.Collectors
import java.util.stream.IntStream
import reactor.core.publisher.Mono

class AzureTestUtils {
    fun getCertificatePropertiesPagedFlux(
        certificatePropertiesList: List<CertificateProperties>
    ): PagedFlux<CertificateProperties> {
        val httpHeaders =
            HttpHeaders()
                .set(HttpHeaderName.fromString("header1"), "value1")
                .set(HttpHeaderName.fromString("header2"), "value2")
        val httpRequest = HttpRequest(HttpMethod.GET, "http://localhost")

        val deserializedHeaders = "header1,value1,header2,value2"
        val pagedResponses: List<PagedResponse<CertificateProperties>> =
            IntStream.range(0, certificatePropertiesList.size)
                .boxed()
                .map { i: Int ->
                    createPagedResponse(
                        httpRequest,
                        httpHeaders,
                        deserializedHeaders,
                        i,
                        certificatePropertiesList,
                        certificatePropertiesList.size,
                    )
                }
                .collect(Collectors.toList())

        return PagedFlux(
            { if (pagedResponses.isEmpty()) Mono.empty() else Mono.just(pagedResponses.first()) },
            { continuationToken: String? -> getNextPage(continuationToken, pagedResponses) },
        )
    }

    private fun getNextPage(
        continuationToken: String?,
        pagedResponses: List<PagedResponse<CertificateProperties>>,
    ): Mono<PagedResponse<CertificateProperties>> {
        if (continuationToken.isNullOrEmpty()) {
            return Mono.empty()
        }

        val parsedToken = continuationToken.toInt()
        if (parsedToken >= pagedResponses.size) {
            return Mono.empty()
        }

        return Mono.just(pagedResponses[parsedToken])
    }

    private fun createPagedResponse(
        httpRequest: HttpRequest,
        httpHeaders: HttpHeaders,
        deserializedHeaders: String,
        i: Int,
        certificatePropertiesList: List<CertificateProperties>,
        noOfPages: Int,
    ): PagedResponseBase<String?, CertificateProperties> {
        return PagedResponseBase<String?, CertificateProperties>(
            httpRequest,
            200,
            httpHeaders,
            listOf(certificatePropertiesList[i]),
            if (i < noOfPages - 1) (i + 1).toString() else null,
            deserializedHeaders,
        )
    }
}

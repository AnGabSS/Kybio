package mihon.desktop.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.OAuthTokens
import java.awt.Desktop
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeoutException

class DesktopGoogleAuthProvider(
    private val oauthClient: GoogleOAuthClient,
    private val openBrowser: (URI) -> Unit = { uri ->
        if (!Desktop.isDesktopSupported()) {
            throw IOException("Desktop browser launch is not supported on this platform")
        }
        Desktop.getDesktop().browse(uri)
    },
    private val createHttpServer: () -> HttpServer = {
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    },
) {

    suspend fun signIn(timeoutMs: Long = 180_000L): Result<OAuthTokens> {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }

        val callbackResult = CompletableDeferred<CallbackResult>()
        var server: HttpServer? = null

        return try {
            val boundServer = withContext(Dispatchers.IO) {
                createHttpServer()
            }
            server = boundServer
            val port = boundServer.address.port
            val redirectUri = "http://127.0.0.1:$port/callback"
            val session = oauthClient.createAuthSession(redirectUri = redirectUri)

            boundServer.createContext("/callback") { exchange ->
                handleCallback(
                    exchange = exchange,
                    expectedState = session.state,
                    callbackResult = callbackResult,
                )
            }

            withContext(Dispatchers.IO) {
                boundServer.start()
                openBrowser(URI(session.authorizeUrl))
            }

            val received = withTimeoutOrNull(timeoutMs) {
                callbackResult.await()
            } ?: return Result.failure(
                TimeoutException("Tempo esgotado aguardando confirmação no navegador."),
            )

            when (received) {
                is CallbackResult.Error -> Result.failure(IllegalStateException(received.message))
                is CallbackResult.Code -> {
                    val tokens = oauthClient.exchangeCode(
                        code = received.code,
                        codeVerifier = session.codeVerifier,
                        redirectUri = redirectUri,
                    )
                    Result.success(tokens)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            val activeServer = server
            if (activeServer != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    activeServer.stop(0)
                }
            }
        }
    }

    private fun handleCallback(
        exchange: HttpExchange,
        expectedState: String,
        callbackResult: CompletableDeferred<CallbackResult>,
    ) {
        var resultToComplete: CallbackResult? = null
        var stateAuthenticated = false
        try {
            if (!exchange.requestMethod.equals("GET", ignoreCase = true)) {
                sendHtmlResponse(
                    exchange = exchange,
                    statusCode = 405,
                    title = "Kybio — Método não permitido",
                    heading = "Solicitação inválida",
                    message = "O retorno OAuth aceita apenas solicitações GET.",
                )
                return
            }

            val params = try {
                parseQueryParams(exchange.requestURI.rawQuery)
            } catch (_: IllegalArgumentException) {
                sendHtmlResponse(
                    exchange = exchange,
                    statusCode = 400,
                    title = "Kybio — Solicitação inválida",
                    heading = "Parâmetros inválidos",
                    message = "A resposta de autenticação contém parâmetros inválidos. " +
                        "Você pode fechar esta aba e tentar novamente no Kybio.",
                )
                return
            }

            val state = params["state"]
            if (state == null || !constantTimeEquals(state, expectedState)) {
                sendHtmlResponse(
                    exchange = exchange,
                    statusCode = 400,
                    title = "Kybio — Erro de segurança",
                    heading = "Validação de segurança falhou",
                    message = "A resposta de autenticação não corresponde à sessão iniciada no Kybio. " +
                        "Você pode fechar esta aba e tentar novamente.",
                )
                return
            }
            stateAuthenticated = true

            val error = params["error"]?.takeIf { it.isNotBlank() }
            if (error != null) {
                val userMessage = if (error == "access_denied") {
                    "O acesso foi cancelado ou negado na sua conta Google."
                } else {
                    "O Google retornou um erro durante a autorização."
                }
                sendHtmlResponse(
                    exchange = exchange,
                    statusCode = 400,
                    title = "Kybio — Erro na autenticação",
                    heading = "Não foi possível concluir a autenticação",
                    message = "$userMessage Você pode fechar esta aba e tentar novamente no Kybio.",
                )
                resultToComplete = CallbackResult.Error("Google OAuth error: $error")
                return
            }

            val code = params["code"]?.takeIf { it.isNotBlank() }
            if (code == null) {
                sendHtmlResponse(
                    exchange = exchange,
                    statusCode = 400,
                    title = "Kybio — Código ausente",
                    heading = "Código de autorização ausente",
                    message = "Nenhum código de autorização foi recebido do Google. " +
                        "Você pode fechar esta aba e tentar novamente no Kybio.",
                )
                resultToComplete = CallbackResult.Error("Missing authorization code in OAuth callback")
                return
            }

            sendHtmlResponse(
                exchange = exchange,
                statusCode = 200,
                title = "Kybio — Google Drive",
                heading = "Autenticação concluída",
                message = "Sua conta Google foi conectada ao Kybio. " +
                    "Você já pode fechar esta aba e voltar ao aplicativo.",
            )
            resultToComplete = CallbackResult.Code(code)
        } catch (e: Throwable) {
            if (stateAuthenticated) {
                resultToComplete = CallbackResult.Error(e.message ?: "Failed to process OAuth callback")
            }
        } finally {
            exchange.close()
            resultToComplete?.let { callbackResult.complete(it) }
        }
    }

    private fun sendHtmlResponse(
        exchange: HttpExchange,
        statusCode: Int,
        title: String,
        heading: String,
        message: String,
    ) {
        val html = """
            <!doctype html>
            <html lang="pt-BR">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>$title</title>
              <style>
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background: #121216;
                  color: #f4f4f6;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                  margin: 0;
                  padding: 24px;
                }
                .card {
                  max-width: 440px;
                  background: #1c1c22;
                  border: 1px solid #2e2e38;
                  border-radius: 16px;
                  padding: 28px;
                  text-align: center;
                }
                h1 { font-size: 20px; margin: 0 0 12px; }
                p { font-size: 14px; line-height: 1.5; color: #c7c7d1; margin: 0; }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>$heading</h1>
                <p>$message</p>
              </div>
            </body>
            </html>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(statusCode, html.size.toLong())
        exchange.responseBody.use { body ->
            body.write(html)
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&')
            .filter { it.isNotBlank() }
            .associate { pair ->
                val parts = pair.split('=', limit = 2)
                val key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8)
                val value = if (parts.size > 1) URLDecoder.decode(parts[1], StandardCharsets.UTF_8) else ""
                key to value
            }
    }

    private fun constantTimeEquals(first: String, second: String): Boolean {
        return MessageDigest.isEqual(
            first.toByteArray(StandardCharsets.UTF_8),
            second.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private sealed interface CallbackResult {
        data class Code(val code: String) : CallbackResult
        data class Error(val message: String) : CallbackResult
    }
}

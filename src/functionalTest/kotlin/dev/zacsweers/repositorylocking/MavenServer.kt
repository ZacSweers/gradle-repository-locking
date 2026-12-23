package dev.zacsweers.repositorylocking

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Serves Maven fixtures and records all request paths, including HEAD requests and misses. */
internal class MavenServer(private val root: File) : AutoCloseable {
  val requests = CopyOnWriteArrayList<String>()
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

  init {
    server.createContext("/") { exchange ->
      exchange.use {
        val path = exchange.requestURI.path
        requests.add(path)

        val file = root.resolve(path.drop(1)).canonicalFile
        if (!file.toPath().startsWith(root.canonicalFile.toPath()) || !file.isFile) {
          exchange.sendResponseHeaders(404, -1)
        } else if (exchange.requestMethod == "HEAD") {
          exchange.responseHeaders.set("Content-Length", file.length().toString())
          exchange.sendResponseHeaders(200, -1)
        } else {
          exchange.sendResponseHeaders(200, file.length())
          exchange.responseBody.write(file.readBytes())
        }
      }
    }
    server.start()
  }

  fun url(name: String): String = "http://127.0.0.1:${server.address.port}/$name"

  fun repository(name: String, options: String = ""): String =
    "maven { url = uri('${url(name)}/'); $options }"

  override fun close() {
    server.stop(0)
  }
}

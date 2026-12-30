package tests

import java.io.IOException

import scala.meta.internal.metals.KotlinLoader

class KotlinLoaderSuite extends munit.FunSuite {

  test("download-again-5-minutes-after-each-failure") {
    val fiveMinutes = 5 * 60 * 1000 * 1000 * 1000L
    var time = 0L
    var downloads = 0
    val loader = new KotlinLoader(
      () => {
        downloads += 1
        if (downloads <= 2) throw new IOException(s"offline $downloads")
        else Nil
      },
      () => time,
    )
    def failure() = intercept[IOException](loader.classLoader).getMessage

    assertEquals(failure(), "offline 1")
    time = fiveMinutes - 1
    assertEquals(failure(), "offline 1")
    time = fiveMinutes
    assertEquals(failure(), "offline 2")
    time = 2 * fiveMinutes - 1
    assertEquals(failure(), "offline 2")
    assertEquals(downloads, 2)
    time = 2 * fiveMinutes
    val classLoader = loader.classLoader
    assertEquals(loader.classLoader, classLoader)
    assertEquals(downloads, 3)
  }
}

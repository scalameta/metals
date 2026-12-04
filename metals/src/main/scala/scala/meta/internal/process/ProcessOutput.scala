package scala.meta.internal.process

import java.io.OutputStream

enum ProcessOutput {
  case Lines(f: String => Unit)
  case RawBytes(sink: OutputStream)
}

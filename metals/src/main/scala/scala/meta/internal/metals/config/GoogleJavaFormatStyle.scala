package scala.meta.internal.metals.config

import com.google.googlejavaformat.java.JavaFormatterOptions.Style

enum GoogleJavaFormatStyle(val toJavaStyle: Style) {
  case Google extends GoogleJavaFormatStyle(Style.GOOGLE)
  case Aosp extends GoogleJavaFormatStyle(Style.AOSP)
}

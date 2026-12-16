package tests.feature

import scala.meta.internal.metals.{BuildInfo => V}

import tests.QuickBuildInitializer
import tests.QuickBuildLayout

class CrossDebugSuite
    extends BaseCrossDebugSuite(
      "cross-debug",
      QuickBuildInitializer,
      QuickBuildLayout,
    )

class CrossDebug39Suite
    extends BaseCrossDebugSuite(
      s"cross-debug-${V.scalaLTS39}",
      QuickBuildInitializer,
      QuickBuildLayout,
      V.scalaLTS39,
    )

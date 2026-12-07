package scala.meta.internal.bsp

import ch.epfl.scala.bsp4j.BspConnectionDetails

/**
 * The resolved BSP Connection details from a workspace. This can either exists
 * or not, and also distinguises between multiple resolved .bsp/<entries> and a
 * single resolved entry such as .bsp/sbt.json
 */
enum BspResolvedResult {
  case ResolvedNone, RegenerateBspConfig, ResolvedBloop
  case ResolvedBspOne(details: BspConnectionDetails)
  case ResolvedMultiple(md5: String, details: List[BspConnectionDetails])
}

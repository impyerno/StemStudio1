package com.sofia.stemstudio
import org.junit.Test
import org.junit.Assert.*
class MegaCatalogTest {
 @Test fun allHeadsAndManualChoice(){
  assertEquals(53,MegaCatalog.titles.size)
  assertEquals(listOf("accordion","oboe"),MegaCatalog.choose(mapOf("Accordion" to .65f),setOf("oboe")))
  assertEquals(listOf("electric-guitar"),MegaCatalog.choose(mapOf("Electric guitar" to .5f,"Guitar" to .7f),emptySet()))
  assertEquals(listOf("drums"),MegaCatalog.choose(mapOf("Drum kit" to .8f,"Hi-hat" to .4f),emptySet()))
 }
}

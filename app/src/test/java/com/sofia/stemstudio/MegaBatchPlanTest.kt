package com.sofia.stemstudio

import org.junit.Test
import org.junit.Assert.*
class MegaBatchPlanTest {
 @Test fun durationAndContinuousCrossfade() {
   for (window in listOf(44032,66048,88064)) {
     for(total in listOf(1,window,window+1,44100*395)) {
       val chunks=MegaBatchPlan.blocks(total,window,window/4)
       assertEquals(total,chunks.sumOf{it.emit})
       assertTrue(chunks.first().first)
       assertTrue(chunks.last().last)
       assertEquals(1,chunks.count{it.last})
       chunks.zipWithNext().forEach{(a,b)->assertEquals(a.start+a.emit,b.start)}
     }
   }
 }
 @Test fun fastCoversWholeSongWithoutHundredsOfCalls() {
   val total=395*16000
   val fast=MegaBatchPlan.detectionStarts(total,mode=MegaBatchPlan.Mode.FAST)
   val full=MegaBatchPlan.detectionStarts(total,mode=MegaBatchPlan.Mode.THOROUGH)
   assertTrue(fast.size<=64)
   assertTrue(full.size>800)
   assertEquals(0,fast.first())
   assertEquals(total-15600,fast.last())
   assertTrue(MegaBatchPlan.detectionStarts(total,mode=MegaBatchPlan.Mode.MANUAL).isEmpty())
   assertEquals(listOf(0),MegaBatchPlan.detectionStarts(2000,mode=MegaBatchPlan.Mode.FAST))
 }
 @Test fun noLimitOnInstrumentSelection() {
   assertEquals(53,MegaCatalog.choose(emptyMap(),MegaCatalog.titles.keys).size)
 }
}

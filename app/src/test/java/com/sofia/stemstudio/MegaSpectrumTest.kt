package com.sofia.stemstudio

import kotlin.math.*
import org.junit.Test
import org.junit.Assert.*

class MegaSpectrumTest {
 @Test fun centeredStftReconstructsStereo(){
  val n=44032; val m=MegaSpectrum(n)
  val x=FloatArray(n*2){i->(sin(i% n*2*PI*(if(i<n)110 else 441)/44100)*0.45).toFloat()}
  val s=m.encode(x)
  assertEquals(m.frames*4100,s.size)
  val mask=FloatArray(s.size){if(it%2==0)1f else 0f}
  val y=m.decode(s,mask,false)
  assertTrue(x.indices.maxOf{abs(x[it]-y[it])}<0.00005f)
 }
}

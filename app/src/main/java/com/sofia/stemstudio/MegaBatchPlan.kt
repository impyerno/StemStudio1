package com.sofia.stemstudio

internal object MegaBatchPlan {
    const val DEFAULT_BATCH=8
    enum class Mode { FAST, THOROUGH, MANUAL }
    fun detectionStarts(total:Int, size:Int=15600, hop:Int=7800, mode:Mode):List<Int> {
        require(total>0 && size>0 && hop>0)
        val last=(total-size).coerceAtLeast(0)
        return if(mode==Mode.THOROUGH) (0..last step hop).toList().plus(last).distinct()
        else if(mode==Mode.MANUAL) emptyList()
        else {
            // 32 locations uniformly spread over the entire song, two adjacent windows each.
            // Short clips use every window. Rare/very short parts can be missed; thorough and
            // manual modes remain available without restricting the number of instruments.
            val all=(0..last step hop).toList().plus(last).distinct()
            if(all.size<=64)all else (0 until 32).flatMap { i->
                val pos=(last.toLong()*i/31).toInt()
                listOf(pos,(pos+hop).coerceAtMost(last))
            }.distinct().sorted()
        }
    }
    data class Block(val start:Int,val count:Int,val emit:Int,val first:Boolean,val last:Boolean)
    fun blocks(total:Int,window:Int,overlap:Int):List<Block> {
        require(total>0 && overlap in 1 until window)
        val step=window-overlap
        val out=mutableListOf<Block>();var start=0
        while(start<total){
            val count=minOf(window,total-start);val last=count==total-start
            out.add(Block(start,count,if(last)count else step,start==0,last))
            if(last)break
            start+=step
        }
        return out
    }
}

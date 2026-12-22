package com.sofia.stemstudio

import kotlin.math.*

/** Host STFT matching BS-RoFormer: 2048 periodic Hann, hop 512, centered reflect padding. */
internal class MegaSpectrum(val window:Int) {
    companion object { const val FFT=2048; const val HOP=512; const val BINS=FFT/2+1; const val WIDTH=BINS*4 }
    val frames=window/HOP+1
    val latent=frames*62*256
    private val hann=FloatArray(FFT){ (0.5-0.5*cos(2*PI*it/FFT)).toFloat() }
    private val cosTable=FloatArray(FFT/2){cos(2*PI*it/FFT).toFloat()}
    private val sinTable=FloatArray(FFT/2){sin(2*PI*it/FFT).toFloat()}
    private fun reflect(i:Int):Int = when { i<0 -> -i; i>=window -> 2*window-2-i; else->i }
    private fun fft(r:FloatArray,im:FloatArray,inverse:Boolean) {
        var j=0
        for(i in 1 until FFT) {
            var bit=FFT shr 1
            while((j and bit) != 0){j=j xor bit;bit=bit shr 1};j=j xor bit
            if(i<j){val a=r[i];r[i]=r[j];r[j]=a;val b=im[i];im[i]=im[j];im[j]=b}
        }
        var length=2
        while(length<=FFT) {
            val half=length/2;val stride=FFT/length
            for(base in 0 until FFT step length) for(k in 0 until half) {
                val c=cosTable[k*stride];val s=sinTable[k*stride]*(if(inverse)1 else -1)
                val a=base+k;val b=a+half
                val re=c*r[b]-s*im[b];val zi=s*r[b]+c*im[b]
                r[b]=r[a]-re;im[b]=im[a]-zi;r[a]+=re;im[a]+=zi
            }
            length*=2
        }
        if(inverse)for(i in 0 until FFT){r[i]/=FFT.toFloat();im[i]/=FFT.toFloat()}
    }
    fun encode(stereo:FloatArray):FloatArray {
        require(stereo.size==2*window)
        val packed=FloatArray(frames*WIDTH);val r=FloatArray(FFT);val im=FloatArray(FFT)
        for(t in 0 until frames) for(c in 0..1){
            for(j in 0 until FFT){r[j]=stereo[c*window+reflect(t*HOP+j-FFT/2)]*hann[j];im[j]=0f}
            fft(r,im,false)
            for(f in 0 until BINS){val k=t*WIDTH+f*4+c*2;packed[k]=r[f];packed[k+1]=im[f]}
        }
        return packed
    }
    fun decode(packed:FloatArray,mask:FloatArray,zeroDc:Boolean=true):FloatArray {
        require(packed.size==frames*WIDTH && mask.size==packed.size)
        val out=Array(2){FloatArray(window+FFT)};val norm=FloatArray(window+FFT)
        val r=FloatArray(FFT);val im=FloatArray(FFT)
        for(t in 0 until frames){
            val start=t*HOP
            for(j in 0 until FFT)norm[start+j]+=hann[j]*hann[j]
            for(c in 0..1){
                for(f in 0 until BINS){
                    val k=t*WIDTH+f*4+c*2;val a=packed[k];val b=packed[k+1];val m=mask[k];val n=mask[k+1]
                    var re=a*m-b*n;var zi=a*n+b*m
                    if(f==0&&zeroDc){re=0f;zi=0f}
                    if(f==0||f==FFT/2)zi=0f
                    r[f]=re;im[f]=zi
                    if(f>0&&f<FFT/2){r[FFT-f]=re;im[FFT-f]=-zi}
                }
                fft(r,im,true)
                for(j in 0 until FFT)out[c][start+j]+=r[j]*hann[j]
            }
        }
        return FloatArray(2*window){i-> val c=i/window;val k=i%window+FFT/2;out[c][k]/norm[k].coerceAtLeast(1e-8f)}
    }
}

"""Run actual native model on deterministic 12s synthetic sound; no personal audio."""
import array, math, os, pathlib, subprocess, sys, tempfile, wave, hashlib
engine, model = (str(pathlib.Path(s).resolve()) for s in sys.argv[1:])
n=44100*12
with tempfile.TemporaryDirectory() as d:
    p=pathlib.Path(d); raw=p/'sound.f32'; out=p/'stems'; out.mkdir()
    x=array.array('f')
    for i in range(n):
        t=i/44100; pulse=math.exp(-20*(t%0.5))*math.sin(2*math.pi*70*t)
        bass=.15*math.sin(2*math.pi*110*t); key=.1*math.sin(2*math.pi*440*t)
        x.extend((bass+key+.1*pulse,bass+.7*key+.1*pulse))
    with raw.open('wb') as f: x.tofile(f)
    env=dict(os.environ,SD_NO_GPU='1',SD_THREADS='2')
    subprocess.run([engine,'separate',model,str(raw),str(out),'1'],check=True,env=env,timeout=600)
    digests=set()
    for name in ('drums','bass','other','vocals','guitar','piano'):
        with wave.open(str(out/(name+'.wav'))) as w:
            assert (w.getnchannels(),w.getframerate(),w.getsampwidth(),w.getnframes())==(2,44100,2,n)
            pcm=w.readframes(n);digests.add(hashlib.sha256(pcm).digest())
    assert len(digests)>1,'duplicate audio stems'
    print('PASS: native model wrote six synchronized, full-duration WAVs; not a recognition-quality benchmark')

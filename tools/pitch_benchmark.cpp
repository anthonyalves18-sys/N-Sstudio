// Host only. First iteration warms caches, following five include measured output.
#include "Tune.h"
#include <chrono>
#include <cstdio>
#include <cassert>
int main() {
    int rate=48000,n=rate*10;
    std::vector<float> samples(n);
    double phase=0;
    for(int i=0;i<n;i++){
        phase+=2*M_PI*(226+4*sin(i*32./rate))/rate;
        samples[i]=.25*sin(phase)+.08*sin(2*phase);
    }
    WavWriter w;
    assert(w.open("/tmp/phrase.wav",rate,WavWriter::Format::Float32));
    w.writeSamples((uint8_t*)samples.data(),n*4);
    assert(w.finalize());
    float params[]={0,0,85,45,40,8,1, 48000,144000,59,100,70,144000,240000,57,100,70};
    std::vector<float>data;
    for(int i=0;i<6;i++) {
        auto t=std::chrono::steady_clock::now();
        assert(tune::render("/tmp/phrase.wav","/tmp/r.wav",params,1,data,{},2,true));
        printf("%.1f ms %zu bytes\n",std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-t).count(),data.size()*4);
    }
}

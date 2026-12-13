#include "oldTune.h"
#include "Tune.h"
#include <cassert>
#include <fstream>
#include <iterator>
#include <iostream>
#include <chrono>
#include <random>
std::string bytes(const char *file) {
    std::ifstream in(file,std::ios::binary);
    return std::string(std::istreambuf_iterator<char>(in),{});
}
int main(){
    int tests=0;
    for(int rate:{44100,48000}) for (int channels:{1,2}) {
        std::vector<float>x(3*rate*channels);
        std::mt19937 gen(945);
        double phase=0;
        for(int i=0;i<rate*3;i++){
            phase+=2*M_PI*(i<rate?86+4*sin(i*30./rate):223+3*sin(i*20./rate))/rate;
            double t=i/double(rate);
            for(int c=0;c<channels;c++) x[i*channels+c]=t<.15?0:t>2.5?.1*(gen()/double(gen.max())-.5):(.23+c*.025)*sin(phase)+.05*sin(2*phase);
        }
        WavWriter w;
        assert(w.open("/tmp/ab.wav",rate,WavWriter::Format::Float32,channels));
        w.writeSamples((uint8_t*)x.data(),x.size()*4);
        assert(w.finalize());
        for(int scale=0;scale<3;scale++) for(int formant=0;formant<2;formant++) {
            float p[]={7.f,float(scale),85,45,40,8,float(formant)};
            std::vector<float> first,second;
            assert(baseline::render("/tmp/ab.wav","/tmp/old.wav",p,.85,first));
            assert(tune::render("/tmp/ab.wav","/tmp/new.wav",p,.85,second,{},0,true));
            assert(bytes("/tmp/old.wav")==bytes("/tmp/new.wav"));
            assert(std::equal(first.begin(),first.end(),second.begin()));
            tests++;
        }
    }
    printf("%d output WAVs and source indicators exactly equal\n", tests);
}

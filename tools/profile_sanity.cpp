#include "OfflineProfile.h"
#include <cassert>
#include <cstdio>
int main(){
    const char *file="/tmp/nos-profile.wav";
    for(int hz:{84,220,12000}) {
        WavWriter w;
        assert(w.open(file,48000,WavWriter::Format::I16,2));
        std::vector<int16_t> s(2*48000);
        for(int i=0;i<48000;i++) {
            float x=.8*std::sin(2*3.141592653589793*i*hz/48000+.7853981634);
            s[2*i]=s[2*i+1]=int16_t(x*32767);
        }
        w.writeSamples(reinterpret_cast<uint8_t*>(s.data()),s.size()*2);
        assert(w.finalize());
        std::vector<float> output;
        assert(profile::analyze(file,true,output,[]{return false;}));
        assert(output.size()==21 && output[0]>.78 && output[0]<.9);
        if(hz<1000) assert(std::abs(output[10]-hz)<1);
        printf("%d Hz · interpolated peak %.4f · periodicity %.2f Hz\n",hz,output[0],output[10]);
        assert(!profile::analyze(file,false,output,[]{return true;}));
    }
    std::remove(file);
}

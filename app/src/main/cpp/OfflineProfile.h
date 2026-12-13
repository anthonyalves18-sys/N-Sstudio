#pragma once
#include "Tune.h"
#include <array>
#include <functional>
#include <vector>

// Offline only. 4x windowed-sinc interpolation estimates intersample peaks.
// This is a headroom guard, not a certified true-peak meter.
namespace profile {
struct Peak {
    static constexpr int taps=16;
    float kernel[3][taps]{};
    float best=0;
    Peak() {
        constexpr double pi=3.141592653589793;
        for(int j=0;j<3;j++) {
            double sum=0;
            for(int k=0;k<taps;k++) {
                double x=k-7-(j+1)*.25;
                double coeff=std::sin(pi*x)/(pi*x)*(.5+.5*std::cos(pi*x/8));
                kernel[j][k]=float(coeff);
                sum+=coeff;
            }
            for(auto &v:kernel[j]) v/=float(sum);
        }
    }
    void take(const float *stereo) {
        for(int ch=0;ch<2;++ch) {
            float a=0,b=0,c=0;
            for(int i=0;i<taps;++i) {
                float v=stereo[2*i+ch];
                a+=v*kernel[0][i];
                b+=v*kernel[1][i];
                c+=v*kernel[2][i];
            }
            best=std::max({best,std::abs(stereo[14+ch]),std::abs(a),std::abs(b),std::abs(c)});
        }
    }
};
// Result starts with the peak, followed by 50 ms monophonic pitch observations.
inline bool analyze(const std::string& path,bool voice,std::vector<float>& result,
                    const std::function<bool()>& stop) {
    WavReader r;
    std::string error;
    if(!r.open(path,error) || r.sampleRate()!=48000 || r.channels()!=2) return false;
    Peak peak;
    result.assign(1,0);
    constexpr int block=2400;
    std::array<float,2*(block+16)> pcm{};
    std::array<float,1920> mono{};
    for(int64_t pos=0;pos<r.frames();pos+=block) {
        if(stop()) return false;
        const int n=int(std::min<int64_t>(block,r.frames()-pos));
        if(r.readFrames(pos,n,pcm.data()+30,2)!=n) return false;
        for(int i=0;i<n;i++) peak.take(pcm.data()+2*i);
        if(voice) {
            for(int i=0;i<1920;i++) mono[i]=i<n ? .5f*(pcm[30+2*i]+pcm[31+2*i]) : 0;
            result.push_back(tune::detect(mono.data(),1920,48000));
        }
        for(int i=0;i<30;i++) pcm[i]=pcm[2*n+i];
    }
    std::fill_n(pcm.data()+30,16,0.f);
    for(int i=0;i<8;i++) peak.take(pcm.data()+2*i);
    result[0]=peak.best;
    return true;
}
}

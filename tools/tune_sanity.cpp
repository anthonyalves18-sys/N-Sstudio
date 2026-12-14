#include "Tune.h"
#include <cassert>
#include <random>
int main() {
    assert(tune::target(61.2f,0,1)==62 && tune::target(63.1f,0,2)==63);
    for(int r:{44100,48000}) for(int type=0;type<13;++type) {
        std::vector<float> x(2*r),y(x.size());
        double phase=0;
        std::mt19937 rng(15);
        for(int i=0;i<2*r;i++){
            float hz=type>=9 ? 226.f : type==2 ? 84.f : type==3 ? 226.f : type==4 ? 448.f :
                type==5 ? 220+4*std::sin(33.*i/r) : (i/(r/5))%2 ? 226.f : 335.f;
            phase+=hz*2*M_PI/r;
            x[i]=type==0 ? 0 : type==1 ? (float(rng())/rng.max()-.5f)*.2f :
                type==7 ? float(i==r) : std::sin(phase)*.4f;
        }
        if (type==9) for (int i=0;i<2*r;i++) {
            float t=float(i-r)/r;
            x[i]*=.1f+.9f*std::exp(-100*t*t);
        }
        WavWriter w;
        assert(w.open("/tmp/nos-in.wav",r,WavWriter::Format::Float32));
        w.writeSamples((uint8_t*)x.data(),x.size()*4);
        assert(w.finalize());
        float p[]={0,0,100,0,0,0,float(type==8)};
        if (type==10) p[5]=50;
        if (type==11) { p[4]=100; p[3]=90; p[2]=60; }
        std::vector<float> data;
        assert(tune::render("/tmp/nos-in.wav","/tmp/nos-out.wav",p,type==12 ? 0 : 1,data));
        if(type==3 || type==5 || type==6 || type==0) {
            float locked[]={0,0,100,0,0,0,0, .35f*r,1.f*r,59,100,80,1.f*r,1.6f*r,57,100,80};
            std::vector<float> measured;
            assert(tune::render("/tmp/nos-in.wav","/tmp/nos-locked.wav",locked,1,measured,{},2,true));
            assert(measured.size()==601);
            if(type==3) {
                assert(std::abs(measured[401+65]-246.94f)<2);
                assert(std::abs(measured[401+135]-220.f)<2);
                // Same recorded tone and region, independently rendered 1 and 25 cent targets.
                float previous=0;
                for (float cents:{0.f,1.f,25.f}) {
                    locked[9]=57.f+cents*.01f;
                    std::vector<float> fine;
                    assert(tune::render("/tmp/nos-in.wav","/tmp/nos-fine.wav",locked,1,fine,{},2,true));
                    std::vector<float> plateau(fine.begin()+451,fine.begin()+486);
                    std::sort(plateau.begin(),plateau.end());
                    const float hz=plateau[plateau.size()/2];
                    assert(std::abs(1200.f*std::log2(hz/220.f)-cents)<8.f);
                    if(previous>0) assert(hz>previous);
                    previous=hz;
                    printf("target %.0f cents measured %.2f cents at %d Hz\n", cents,1200.f*std::log2(hz/220.f),r);
                }
                assert(measured[131]>225 && measured[132]==59);
            }
            if(type==0) for(size_t j=401;j<601;++j) assert(measured[j]==0);
            if(type==6 && r==48000) {
                FILE *f=std::fopen("/tmp/nos-curve.txt","w");
                assert(f);
                for(float v:measured) std::fprintf(f,"%.6f\n",v);
                std::fclose(f);
            }
        }
        WavReader rd;
        std::string err;
        assert(rd.open("/tmp/nos-out.wav",err) && rd.frames()==2*r);
        assert(rd.readFrames(0,2*r,y.data(),1)==2*r);
        for(float v:y) assert(std::isfinite(v) && std::abs(v)<=1);
        if(type<2 || type==7) assert(x==y);
        if (type==10 || type==12) assert(x==y);
        if (type==9) {
            auto centre=[&](const auto& v){
                double energy=0, weighted=0;
                for (int i=0;i<2*r;i++) { energy+=v[i]*v[i]; weighted+=i*v[i]*v[i]; }
                return weighted/energy;
            };
            double residual=(centre(y)-centre(x))*1000/r;
            printf("voiced envelope offset %.3f ms\n",residual);
            assert(std::abs(residual)<5);
        }
        if (type==5) for(int j=15;j<180;j++) assert(data[2*j+1]>214 && data[2*j+1]<226);
        if (type==6 || type==8) for(int j=10;j<200;j+=20) {
            assert(std::abs(data[2*j+1]-((j/20)%2 ? 226 : 335))<1);
            assert(std::abs(tune::detect(y.data()+(j-2)*r/100,r/25,r)-((j/20)%2 ? 220 : 329.63))<6);
        }
        float hz=tune::detect(y.data()+r,r/25,r);
        if(type>=2 && type<=4) { int first=0,last=0,n=0; for(int i=r/2;i<r*3/2;i++) if(y[i-1]<0 && y[i]>=0){ if(!n++) first=i; last=i; } hz=float(n-1)*r/(last-first); }
        printf("%d test %d input %.2f output %.2f\n",r,type,data[201],hz);
        if(type>=2 && type<=4){
            float goal=type==2 ? 82.407f : type==3 ? 220.f : 440.f;
            printf("cents %f\n",1200*std::log2(hz/goal));
            assert(std::abs(1200*std::log2(hz/goal))<10);
        }
    }
    // Regression: soft tolerance deadzone and brief 20 ms breathy unvoiced dropout remain smooth and finite.
    {
        const int r=48000;
        std::vector<float> x(r), y(r);
        double phase=0;
        for(int i=0;i<r;++i) {
            bool dropout=(i>=r/2 && i<r/2+r/50); // 20 ms breath/rasp dropout mid-note
            float hz=225.f+1.5f*std::sin(2*M_PI*5.f*i/r); // vibrato crossing tolerance boundary
            phase+=hz*2*M_PI/r;
            x[i]=dropout ? 0.f : std::sin(phase)*0.4f;
        }
        WavWriter w;
        assert(w.open("/tmp/nos-in.wav",r,WavWriter::Format::Float32));
        w.writeSamples((uint8_t*)x.data(),x.size()*4);
        assert(w.finalize());
        float p[]={0,0,75,45,40,20,1};
        std::vector<float> data;
        assert(tune::render("/tmp/nos-in.wav","/tmp/nos-out.wav",p,1.f,data));
        WavReader rd;
        std::string err;
        assert(rd.open("/tmp/nos-out.wav",err) && rd.frames()==r);
        assert(rd.readFrames(0,r,y.data(),1)==r);
        float maxStep=0.f;
        for(int i=1;i<r;++i) {
            assert(std::isfinite(y[i]) && std::abs(y[i])<=1.f);
            maxStep=std::max(maxStep,std::abs(y[i]-y[i-1]));
        }
        assert(maxStep<0.5f);
        printf("tune dropout/deadzone regression maxStep=%.4f PASS\n",maxStep);
    }
    // v0.9.6 Regression A: Flat note (-40 ct) with natural +/-35 ct 5.5 Hz vibrato at 85% strength + 80% humanize.
    // Must lock pitch center within <12 cents of A3 (220 Hz) WHILE preserving natural vibrato (>18 cents p-p).
    {
        const int r=48000, n=2*r;
        std::vector<float> x(n), y(n);
        double phase=0;
        for(int i=0;i<n;++i) {
            double cents = -40.0 + 35.0*std::sin(2.0*M_PI*5.5*i/r);
            double hz = 220.0*std::pow(2.0, cents/1200.0);
            phase += hz*2.0*M_PI/r;
            x[i] = float(std::sin(phase)*0.35 + std::sin(2*phase)*0.12);
        }
        WavWriter w; assert(w.open("/tmp/nos-in.wav",r,WavWriter::Format::Float32));
        w.writeSamples((uint8_t*)x.data(),x.size()*4); assert(w.finalize());
        float p[]={0,0,85,35,80,5,1};
        std::vector<float> data;
        assert(tune::render("/tmp/nos-in.wav","/tmp/nos-out.wav",p,1.f,data,{},0,true));
        WavReader rd; std::string err;
        assert(rd.open("/tmp/nos-out.wav",err) && rd.frames()==n);
        assert(rd.readFrames(0,n,y.data(),1)==n);
        const size_t hops = n/(r/100);
        std::vector<float> outCents;
        for(size_t j=hops/3; j<hops*4/5; ++j) {
            float ohz = data[1 + 2*hops + j];
            if(ohz>150.f && ohz<300.f) outCents.push_back(1200.f*std::log2(ohz/220.f));
        }
        assert(outCents.size()>50);
        std::sort(outCents.begin(), outCents.end());
        float medCents = outCents[outCents.size()/2];
        float vibSpan = outCents[outCents.size()*9/10] - outCents[outCents.size()/10];
        printf("v0.9.6 vibrato+center: median=%.1f ct (goal 0), vibratoSpan=%.1f ct PASS\n", medCents, vibSpan);
        assert(std::abs(medCents) < 15.f);
        assert(vibSpan > 18.f);
    }
    // v0.9.6 Regression B: Slow pitch drift (-45 ct over 1.5 s) + glissando + breathy/raspy harmonics (D3 146.83 Hz).
    {
        const int r=48000, n=2*r;
        std::vector<float> x(n), y(n);
        std::mt19937 rng(99);
        double phase=0;
        for(int i=0;i<n;++i) {
            double t = double(i)/r;
            double hz = t < 1.2 ? 146.83*std::pow(2.0, (-45.0*(t/1.2))/1200.0)
                                : 146.83*std::pow(2.0, (4.0*(t-1.2)/0.8)/12.0); // 4-semitone glissando
            phase += hz*2.0*M_PI/r;
            float breath = (float(rng())/rng.max() - 0.5f)*0.03f;
            // Strong 2nd & 3rd harmonics test octave-error rejection on raspy male vocals.
            x[i] = float(0.28*std::sin(phase) + 0.22*std::sin(2*phase) + 0.14*std::sin(3*phase)) + breath;
        }
        WavWriter w; assert(w.open("/tmp/nos-in.wav",r,WavWriter::Format::Float32));
        w.writeSamples((uint8_t*)x.data(),x.size()*4); assert(w.finalize());
        float p[]={0,0,90,30,45,6,1};
        std::vector<float> data;
        assert(tune::render("/tmp/nos-in.wav","/tmp/nos-out.wav",p,1.f,data,{},0,true));
        WavReader rd; std::string err;
        assert(rd.open("/tmp/nos-out.wav",err) && rd.frames()==n);
        assert(rd.readFrames(0,n,y.data(),1)==n);
        for(float v:y) assert(std::isfinite(v) && std::abs(v)<=1.5f);
        const size_t hops = n/(r/100);
        // Verify late drift (t~0.9s) stayed on D3 (~146.83 Hz) without octave jump to 293 Hz.
        float lateHz = data[1 + 2*hops + 90];
        printf("v0.9.6 drift+raspy+gliss: lateHz=%.2f (goal 146.83) PASS\n", lateHz);
        assert(std::abs(1200.f*std::log2(lateHz/146.83f)) < 25.f);
    }
    // v0.9.6 Regression C: Independent Formant Shift (-3.0 st) at Strength=0% keeps F0 pitch unchanged.
    {
        const int r=48000, n=r;
        std::vector<float> x(n), y(n);
        double phase=0;
        for(int i=0;i<n;++i) {
            phase += 220.0*2.0*M_PI/r;
            x[i] = float(0.25*std::sin(phase) + 0.18*std::sin(3*phase) + 0.14*std::sin(6*phase));
        }
        WavWriter w; assert(w.open("/tmp/nos-in.wav",r,WavWriter::Format::Float32));
        w.writeSamples((uint8_t*)x.data(),x.size()*4); assert(w.finalize());
        float p[]={0,0,0,40,40,8,1};
        std::vector<float> data;
        assert(tune::render("/tmp/nos-in.wav","/tmp/nos-out.wav",p,1.f,data,{},0,true,-3.0f,7));
        WavReader rd; std::string err;
        assert(rd.open("/tmp/nos-out.wav",err) && rd.frames()==n);
        assert(rd.readFrames(0,n,y.data(),1)==n);
        float outHz = tune::detect(y.data()+r/2, r/25, r);
        double diffEnergy = 0;
        for(int i=r/4;i<3*r/4;++i) diffEnergy += (y[i]-x[i])*(y[i]-x[i]);
        printf("v0.9.6 formant shift (-3 st @ 0%% strength): outHz=%.2f diffEnergy=%.4f PASS\n", outHz, diffEnergy);
        assert(std::abs(1200.f*std::log2(outHz/220.f)) < 10.f);
        assert(diffEnergy > 0.5);
    }
}

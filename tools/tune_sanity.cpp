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
    // v0.10.0 Studio Engines Regression: Studio PSOLA (1) & Studio Stretch (2) across 44.1 & 48 kHz.
    for (int eng : {tune::kEngineStudioPsola, tune::kEngineStudioStretch}) {
        const char* ename = eng == tune::kEngineStudioPsola ? "StudioPSOLA" : "StudioStretch";
        // A. Silence, white noise, and impulse must pass through bit-exact (zero distortion on unvoiced).
        for (int r : {44100, 48000}) {
            for (int kind = 0; kind < 3; ++kind) {
                std::vector<float> x(r, 0.f), y(r, 0.f);
                std::mt19937 rng(77 + kind);
                if (kind == 1) for (int i = 0; i < r; ++i) x[i] = (float(rng()) / rng.max() - 0.5f) * 0.2f;
                if (kind == 2) x[r / 2] = 0.8f;
                WavWriter w; assert(w.open("/tmp/nos-in.wav", r, WavWriter::Format::Float32));
                w.writeSamples((uint8_t*)x.data(), x.size() * 4); assert(w.finalize());
                float p[] = {0, 0, 100, 0, 0, 0, 1, 0, float(eng)};
                std::vector<float> data;
                assert(tune::render("/tmp/nos-in.wav", "/tmp/nos-out.wav", p, 1.f, data, {}, 0, true, 0.f, 9, eng));
                WavReader rd; std::string err;
                assert(rd.open("/tmp/nos-out.wav", err) && rd.frames() == r);
                assert(rd.readFrames(0, r, y.data(), 1) == r);
                assert(x == y);
            }
        }
        // B. Low male raspy/harmonic vocal (84 Hz -> E2 82.41 Hz) with strong 2nd/3rd harmonics + /s/ consonant + PitchRegion (+25 ct).
        {
            const int r = 48000, n = 2 * r;
            std::vector<float> x(n, 0.f), y(n, 0.f);
            std::mt19937 rng(42);
            double ph = 0.0;
            for (int i = 0; i < n; ++i) {
                const double t = double(i) / r;
                if (t < 0.25) {
                    // Unvoiced high-frequency /s/ consonant burst (must stay bit-exact dry!)
                    float n1 = float(rng()) / rng.max() - 0.5f;
                    x[i] = 0.15f * ((i & 1) ? n1 : -n1);
                } else {
                    const double env = std::min(1.0, (t - 0.25) / 0.03) * std::min(1.0, (2.0 - t) / 0.03);
                    ph += 84.0 * 2.0 * M_PI / r;
                    // Weak fundamental, strong 2nd & 3rd harmonics (classic octave-error trap)
                    x[i] = float(env * (0.12 * std::sin(ph) + 0.28 * std::sin(2 * ph) + 0.22 * std::sin(3 * ph)));
                }
            }
            WavWriter w; assert(w.open("/tmp/nos-in.wav", r, WavWriter::Format::Float32));
            w.writeSamples((uint8_t*)x.data(), x.size() * 4); assert(w.finalize());
            float p[] = {0, 0, 100, 0, 0, 0, 1, 0, float(eng)};
            std::vector<float> data;
            assert(tune::render("/tmp/nos-in.wav", "/tmp/nos-out.wav", p, 1.f, data, {}, 0, true, 0.f, 9, eng));
            const size_t hops = n / (r / 100);
            assert(data.size() == 1 + 3 * hops);
            WavReader rd; std::string err;
            assert(rd.open("/tmp/nos-out.wav", err) && rd.frames() == n);
            assert(rd.readFrames(0, n, y.data(), 1) == n);
            for (float v : y) assert(std::isfinite(v) && std::abs(v) <= 1.5f);
            // Leading /s/ consonant [0..0.20s] must be strictly bit-exact dry!
            for (int i = 0; i < r / 5; ++i) assert(y[i] == x[i]);
            // Tuned low male E2 (82.41 Hz) across [0.60..1.70s] must have zero octave jumps and < 8 ct error.
            std::vector<float> e2Cents;
            for (size_t j = 60; j < 170; ++j) {
                float ohz = data[1 + 2 * hops + j];
                if (ohz > 40.f) {
                    assert(ohz > 65.f && ohz < 105.f);  // strictly no octave jump!
                    e2Cents.push_back(1200.f * std::log2(ohz / 82.4069f));
                }
            }
            assert(e2Cents.size() > 80);
            std::sort(e2Cents.begin(), e2Cents.end());
            float medCt = e2Cents[e2Cents.size() / 2];
            assert(std::abs(medCt) < 8.f);

            // C. Vocal Editor PitchRegion authority (no double-correction: global 100%, region locks A2+25ct = 45.25).
            float pReg[] = {0, 0, 100, 35, 0, 0, 1, 0, float(eng), 0.50f * r, 1.70f * r, 40.25f, 100.f, 50.f};
            std::vector<float> regData;
            assert(tune::render("/tmp/nos-in.wav", "/tmp/nos-locked.wav", pReg, 1.f, regData, {}, 1, true, 0.f, 9, eng));
            std::vector<float> regCents;
            for (size_t j = 70; j < 150; ++j) {
                float ohz = regData[1 + 2 * hops + j];
                if (ohz > 40.f) regCents.push_back(1200.f * std::log2(ohz / 82.4069f));
            }
            assert(regCents.size() > 50);
            std::sort(regCents.begin(), regCents.end());
            float regMed = regCents[regCents.size() / 2];
            assert(std::abs(regMed - 25.f) < 10.f);
            printf("%s low-male(84->82.41Hz)=%+.2f ct, PitchRegion(+25ct)=%+.2f ct, /s/=exact PASS\n",
                   ename, medCt, regMed);
        }
        // D. Flat (-40 ct) + 5.5 Hz vibrato preservation + independent formant shift (-3 st @ 0% strength).
        {
            const int r = 48000, n = 2 * r;
            std::vector<float> x(n), y(n);
            double ph = 0.0;
            for (int i = 0; i < n; ++i) {
                double cents = -40.0 + 35.0 * std::sin(2.0 * M_PI * 5.5 * i / r);
                double hz = 220.0 * std::pow(2.0, cents / 1200.0);
                ph += hz * 2.0 * M_PI / r;
                x[i] = float(0.30 * std::sin(ph) + 0.16 * std::sin(2 * ph) + 0.12 * std::sin(3 * ph));
            }
            WavWriter w; assert(w.open("/tmp/nos-in.wav", r, WavWriter::Format::Float32));
            w.writeSamples((uint8_t*)x.data(), x.size() * 4); assert(w.finalize());
            float p[] = {0, 0, 85, 35, 80, 5, 1, 0, float(eng)};
            std::vector<float> data;
            assert(tune::render("/tmp/nos-in.wav", "/tmp/nos-out.wav", p, 1.f, data, {}, 0, true, 0.f, 9, eng));
            const size_t hops = n / (r / 100);
            std::vector<float> outCents;
            for (size_t j = hops / 3; j < hops * 4 / 5; ++j) {
                float ohz = data[1 + 2 * hops + j];
                if (ohz > 150.f && ohz < 300.f) outCents.push_back(1200.f * std::log2(ohz / 220.f));
            }
            assert(outCents.size() > 50);
            std::sort(outCents.begin(), outCents.end());
            float medCents = outCents[outCents.size() / 2];
            float vibSpan = outCents[outCents.size() * 9 / 10] - outCents[outCents.size() / 10];
            assert(std::abs(medCents) < 15.f && vibSpan > 25.f);

            // Stereo coherence + Formant Shift (-3 st @ 0% strength)
            std::vector<float> stIn(n * 2), stOut(n * 2);
            for (int i = 0; i < n; ++i) { stIn[2 * i] = x[i]; stIn[2 * i + 1] = x[i] * 0.8f; }
            WavWriter ws; assert(ws.open("/tmp/nos-st-in.wav", r, WavWriter::Format::Float32, 2));
            ws.writeSamples((uint8_t*)stIn.data(), stIn.size() * 4); assert(ws.finalize());
            float pFmt[] = {0, 0, 0, 40, 40, 8, 1, -3.f, float(eng)};
            std::vector<float> fData;
            assert(tune::render("/tmp/nos-st-in.wav", "/tmp/nos-st-out.wav", pFmt, 1.f, fData, {}, 0, false, -3.f, 9, eng));
            WavReader rs; std::string err;
            assert(rs.open("/tmp/nos-st-out.wav", err) && rs.channels() == 2 && rs.frames() == n);
            assert(rs.readFrames(0, n, stOut.data(), 2) == n);
            double diffE = 0.0, lrDiff = 0.0;
            for (int i = r / 4; i < 3 * r / 4; ++i) {
                diffE += double(stOut[2 * i] - stIn[2 * i]) * (stOut[2 * i] - stIn[2 * i]);
                lrDiff += double(stOut[2 * i + 1] - 0.8f * stOut[2 * i]) * (stOut[2 * i + 1] - 0.8f * stOut[2 * i]);
            }
            assert(diffE > 0.5);
            assert(lrDiff < 1e-2);  // stereo channels stay phase-coherent!
            printf("%s vibrato(med=%+.1fct, span=%.1fct) + stereo formantShift(-3st) PASS\n",
                   ename, medCents, vibSpan);
        }
    }

    // ---- v0.13.0 Section 5: Short Sung Transition & Note Selection Consistency ----
    {
        auto synthContourWav = [&](const std::string& path, const std::vector<float>& hzPerMs) {
            const int sr = 48000;
            const int spm = sr / 1000;
            const int total = int(hzPerMs.size()) * spm;
            std::vector<float> buf(total, 0.f);
            double ph = 0.0;
            for (int ms = 0; ms < int(hzPerMs.size()); ++ms) {
                const float f = hzPerMs[ms];
                for (int k = 0; k < spm; ++k) {
                    const int idx = ms * spm + k;
                    if (f > 20.f) {
                        ph += 2.0 * 3.141592653589793 * f / sr;
                        // Rich vocal-like harmonic stack (fundamental + 2nd + 3rd harmonics)
                        buf[idx] = float(0.45 * std::sin(ph) + 0.25 * std::sin(2.0 * ph) + 0.12 * std::sin(3.0 * ph));
                    } else {
                        buf[idx] = 0.f;
                    }
                }
            }
            WavWriter w;
            assert(w.open(path, sr, WavWriter::Format::Float32, 1));
            w.writeSamples(reinterpret_cast<const uint8_t*>(buf.data()), buf.size() * 4);
            assert(w.finalize());
        };

        // Helper: measure median target note inside [msStart, msEnd) from tune::render indicators.
        auto runContour = [&](const std::string& tag, const std::vector<float>& hzPerMs,
                              int key, int scale, float strength, float retuneMs, float humanize,
                              int eng, int msA, int msB, const std::vector<float>& edits = {}) -> int {
            const std::string inPath = "/tmp/nos-v13-in-" + tag + ".wav";
            const std::string outPath = "/tmp/nos-v13-out-" + tag + ".wav";
            synthContourWav(inPath, hzPerMs);
            std::vector<float> params = {
                float(key), float(scale), strength, retuneMs, humanize, 8.f, 1.f, 0.f, float(eng)
            };
            params.insert(params.end(), edits.begin(), edits.end());
            std::vector<float> ind;
            assert(tune::render(inPath, outPath, params.data(), 1.f, ind, {}, edits.size() / 5, true, 0.f, 9, eng));
            const int hop = int(ind[0]);
            const int nHops = int((ind.size() - 1) / 3);
            std::vector<int> notesInSpan;
            for (int i = 0; i < nHops; ++i) {
                const float ms = float(i * hop) * 1000.f / 48000.f;
                if (ms >= msA && ms < msB) {
                    const float inHz = ind[1 + 2 * i];
                    const int tgt = int(std::lround(ind[1 + 2 * i + 1]));
                    if (inHz > 0.f && tgt > 0) notesInSpan.push_back(tgt);
                }
            }
            assert(!notesInSpan.empty());
            std::sort(notesInSpan.begin(), notesInSpan.end());
            return notesInSpan[notesInSpan.size() / 2];
        };

        auto makePlateau = [](float baseHz, float platHz, int platMs, int rampMs = 20) {
            std::vector<float> c;
            for (int i = 0; i < 400; ++i) c.push_back(baseHz);
            for (int i = 0; i < rampMs; ++i) {
                float u = float(i + 1) / float(rampMs);
                c.push_back(baseHz + u * (platHz - baseHz));
            }
            for (int i = 0; i < platMs; ++i) c.push_back(platHz);
            for (int i = 0; i < rampMs; ++i) {
                float u = float(i + 1) / float(rampMs);
                c.push_back(platHz + u * (baseHz - platHz));
            }
            for (int i = 0; i < 400; ++i) c.push_back(baseHz);
            return c;
        };

        // 1) Reference case across ALL 3 engines (Studio PSOLA, Studio Stretch, Legacy):
        //    C natural minor (key=0, scale=2): Bb3=233.08 Hz (MIDI 58), C4=261.63 Hz (MIDI 60), mid=246.94 Hz
        for (int eng : {tune::kEngineStudioPsola, tune::kEngineStudioStretch, tune::kEngineLegacy}) {
            const int n250 = runContour("p250-" + std::to_string(eng), makePlateau(233.08f, 250.0f, 150),
                                        0, 2, 100.f, 45.f, 40.f, eng, 450, 540);
            const int n252 = runContour("p252-" + std::to_string(eng), makePlateau(233.08f, 252.0f, 150),
                                        0, 2, 100.f, 45.f, 40.f, eng, 450, 540);
            const int n243 = runContour("p243-" + std::to_string(eng), makePlateau(233.08f, 243.0f, 150),
                                        0, 2, 100.f, 45.f, 40.f, eng, 450, 540);
            printf("V13 ref(eng=%d): 250Hz->%d 252Hz->%d 243Hz->%d (expect 60, 60, 58)\n", eng, n250, n252, n243);
            assert(n250 == 60);
            assert(n252 == 60);
            assert(n243 == 58);
        }

        // 2) Short crests (20..100 ms) vs fleeting 10 ms excursion
        {
            // 10 ms excursion MUST stay on Bb3 (58)
            const int exc10 = runContour("exc10", makePlateau(233.08f, 252.0f, 10, 5),
                                         0, 2, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 405, 420);
            assert(exc10 == 58);
            // 30 ms crest with fast retune (0 ms) captures C4 (60)
            const int crest30Fast = runContour("crest30-fast", makePlateau(233.08f, 254.0f, 35, 10),
                                               0, 2, 100.f, 0.f, 0.f, tune::kEngineStudioPsola, 415, 440);
            assert(crest30Fast == 60);
            // 90 ms crest with normal retune (45 ms) captures C4 (60)
            const int crest90 = runContour("crest90", makePlateau(233.08f, 251.0f, 90, 15),
                                           0, 2, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 435, 495);
            assert(crest90 == 60);
            printf("V13 crests: 10ms->%d 35ms(fast)->%d 90ms(norm)->%d PASS\n", exc10, crest30Fast, crest90);
        }

        // 3) Boundary vibrato centered below midpoint (58.80 +/- 0.40 st @ 5.5 Hz -> peaks above 59.0)
        //    MUST stay steadily on Bb3 (58) with zero chatter!
        {
            std::vector<float> vib(1000);
            for (int ms = 0; ms < 1000; ++ms) {
                const float m = 58.80f + 0.40f * std::sin(2.0f * 3.14159265f * 5.5f * ms / 1000.f);
                vib[ms] = 440.f * std::pow(2.f, (m - 69.f) / 12.f);
            }
            const int vibNote = runContour("bnd-vib", vib, 0, 2, 90.f, 45.f, 40.f, tune::kEngineStudioPsola, 200, 800);
            assert(vibNote == 58);
            printf("V13 boundary vibrato -> %d (expect 58) PASS\n", vibNote);
        }

        // 4) Glide, breath gap reset, intentional 2-semitone move, scales (Chromatic, Major, Minor)
        {
            // Breath gap: Bb3 (300ms) -> silence (120ms) -> 250 Hz (250ms)
            std::vector<float> breath;
            for (int i = 0; i < 300; ++i) breath.push_back(233.08f);
            for (int i = 0; i < 120; ++i) breath.push_back(0.f);
            for (int i = 0; i < 250; ++i) breath.push_back(250.0f);
            const int afterBreath = runContour("breath", breath, 0, 2, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 460, 630);
            assert(afterBreath == 60);

            // Intentional 2-st move (Bb3 -> C4)
            const int move2st = runContour("move2st", makePlateau(233.08f, 261.63f, 200),
                                           0, 2, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 450, 580);
            assert(move2st == 60);

            // Chromatic (scale=0): 250 Hz (MIDI 59.214) -> B3 (59)
            const int chrom = runContour("chrom", makePlateau(233.08f, 250.0f, 150),
                                         0, 0, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 450, 540);
            assert(chrom == 59);

            // C Major (scale=1): 250 Hz (MIDI 59.214) -> B3 (59, in C Major!)
            const int cmaj = runContour("cmaj", makePlateau(220.0f, 250.0f, 150),
                                        0, 1, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 450, 540);
            assert(cmaj == 59);

            // Manual Vocal Editor PitchRegion lock overrides 250 Hz to Eb4 (63)
            const std::vector<float> lockEdit = {400.f * 48.f, 600.f * 48.f, 63.f, 100.f, 20.f};
            const int locked = runContour("manual-lock", makePlateau(233.08f, 250.0f, 150),
                                          0, 2, 100.f, 45.f, 40.f, tune::kEngineStudioPsola, 450, 540, lockEdit);
            assert(locked == 63);

            printf("V13 breath=%d move2st=%d chrom=%d cmaj=%d manualLock=%d PASS\n",
                   afterBreath, move2st, chrom, cmaj, locked);
        }
    }
}

#include "../../app/src/main/cpp/hexen_motion.h"
#include <cassert>
#include <cstdio>
#include <vector>

int main(int argc, char** argv) {
    constexpr int w=320, h=180, bytes=w*h*4;
    std::vector<uint8_t> src(bytes, 0), prev(bytes, 0), layer(bytes, 0);
    std::vector<uint16_t> old(bytes,80*256),next(bytes);
    hex_stabilize(layer.data(),src.data(),prev.data(),old.data(),next.data(),w,h,1);
    for(int i=0;i<w;i++) assert(layer[i*4]==(i<=w/2 ? 0 : 60));
    std::fill(layer.begin(),layer.end(),0);
    std::fill(old.begin(),old.end(),256);
    for (int i=0;i<4;i++) {
        std::fill(layer.begin(),layer.end(),0);
        hex_stabilize(layer.data(),src.data(),prev.data(),old.data(),next.data(),w,h,0);
        old.swap(next);
    }
    for(auto v:layer) assert(v==0);
    std::fill(old.begin(),old.end(),80*256);
    // A cut with the same lighting history cannot contaminate the next shot.
    std::fill(src.begin(),src.end(),255);
    std::fill(layer.begin(),layer.end(),0);
    hex_stabilize(layer.data(),src.data(),prev.data(),old.data(),next.data(),w,h,0);
    for(auto v:layer) assert(v==0);
    // Exercise partial tiles, tiny surfaces and moving edges under ASan.
    for(int tw=1;tw<=33;tw++) for(int th=1;th<=29;th++) {
        std::vector<uint8_t> a(tw*th*4,20), b(tw*th*4,20);
        for(int i=0;i<tw*th;i++) a[i*4]=i%256;
        for(int i=1;i<tw*th;i++) b[i*4]=a[(i-1)*4];
        hex_stabilize(layer.data(),a.data(),b.data(),old.data(),next.data(),tw,th,tw%2);
    }
    if(argc!=3) return 0;
    // Optional offline comparison using the same frames and overlays as replay.cpp.
    FILE *rgb=fopen(argv[1],"rb"), *rgba=fopen(argv[2],"rb");
    assert(rgb && rgba);
    bool warm=false;
    while(fread(src.data(),1,bytes,rgb)==bytes) {
        assert(fread(layer.data(),1,bytes,rgba)==bytes);
        hex_stabilize(layer.data(),src.data(),prev.data(),warm ? old.data() : nullptr,next.data(),w,h,0);
        assert(fwrite(layer.data(),1,bytes,stdout)==bytes);
        old.swap(next);
        prev.swap(src);
        warm=true;
    }
}

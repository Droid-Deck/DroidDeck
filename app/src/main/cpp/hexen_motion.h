#pragma once
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// Premultiplied RGBA throughout. Only the transparent lighting layer has
// history. Game pixels serve as motion guides and never enter the output.
static inline int hex_distance(const uint8_t *a, const uint8_t *b) {
    return abs(a[0]-b[0]) + 2*abs(a[1]-b[1]) + abs(a[2]-b[2]);
}

static inline void hex_stabilize(uint8_t *layer, const uint8_t *guide,
                                 const uint8_t *old, const uint16_t *history, uint16_t *next,
                                 int w, int h, int split) {
    // Keep sub-code values in history so small edits can converge without
    // rounding back to the same visible value on every frame.
    for (int i=0; i<w*h*4; ++i) next[i]=(uint16_t)(layer[i]*256);
    if (!history) return;
    // Exclude the comparison marker from both motion search and blending.
    const int start = split ? w/2+1 : 0;
    for (int y=0; y<h; y+=8) for (int x=start; x<w; x+=8) {
        const int nx = w-x < 8 ? w-x : 8;
        const int ny = h-y < 8 ? h-y : 8;
        int dx=0, dy=0, best=INT32_MAX;
        // Coarse-to-fine diamond search, biased toward zero in flat areas.
        static const int offsets[][2] = {{0,0},{-1,0},{1,0},{0,-1},{0,1}};
        for (int step=4; step; step/=2) {
            int cx=dx, cy=dy;
            for (int k=step==4 ? 0 : 1; k<5; k++) {
                int u=cx+step*offsets[k][0], v=cy+step*offsets[k][1];
                if (x+u<start || x+u+nx>w || y+v<0 || y+v+ny>h) continue;
                int score=8*(abs(u)+abs(v));
                for (int j=0; j<ny && score<best; j+=2) {
                    for (int i=0; i<nx; i+=2) {
                        int pos=4*((y+j)*w+x+i);
                        score+=hex_distance(guide+pos, old+pos+4*(v*w+u));
                    }
                }
                if (score<best) { best=score; dx=u; dy=v; }
            }
            if (best==0) break;
        }
        // Reject scene cuts and uncovered edges. For a close match the
        // previous estimate carries at most 75% of the new estimate.
        int samples=((nx+1)/2)*((ny+1)/2);
        int confidence=192-2*best/samples;
        if (confidence<=0) continue;
        for (int j=0; j<ny; j++) for (int i=0; i<nx; i++) {
            int p=4*((y+j)*w+x+i), q=p+4*(dy*w+dx);
            int mix=confidence-2*hex_distance(guide+p,old+q);
            if (mix<=0) continue;
            for (int c=0;c<4;c++) {
                int delta=(int)history[q+c]-next[p+c];
                next[p+c]=(uint16_t)(next[p+c]+delta*mix/256);
                layer[p+c]=(uint8_t)((next[p+c]+128)>>8);
            }
        }
    }
}

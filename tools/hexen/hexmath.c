#include <math.h>
#include <stddef.h>
void hex_erf(float *data, size_t size) {
    for (size_t i = 0; i < size; ++i) data[i] = erff(data[i]);
}

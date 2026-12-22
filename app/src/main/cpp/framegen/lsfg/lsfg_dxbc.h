#pragma once

#include <cstdint>
#include <vector>

namespace lsfg {

// With keepBindings the translator's own binding numbers stay, for the caller to renumber.
bool translateDxbc(const uint8_t* bytecode, uint32_t size, std::vector<uint32_t>& outWords,
                   bool keepBindings = false);

}

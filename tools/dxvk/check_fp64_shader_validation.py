#!/usr/bin/env python3
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_keyed_mutex_fence import function

HARNESS = r'''
#include <cstdint>
#include <cstdio>
#include <string>

using HRESULT = int32_t;
using BOOL = int;
using UINT = uint32_t;

constexpr HRESULT S_OK = 0;
constexpr HRESULT E_INVALIDARG = int32_t(0x80070057u);

enum D3D11_FEATURE { D3D11_FEATURE_THREADING, D3D11_FEATURE_DOUBLES };
struct D3D11_FEATURE_DATA_DOUBLES { BOOL DoublePrecisionFloatShaderOps; };

enum VkDriverIdKHR {
  VK_DRIVER_ID_MESA_RADV = 3,
  VK_DRIVER_ID_QUALCOMM_PROPRIETARY = 8,
  VK_DRIVER_ID_MESA_TURNIP = 18,
  VK_DRIVER_ID_MESA_PANVK = 20,
};

namespace dxbc_spv::dxbc { enum class OpCode { eNop, @OPCODES@ }; }

namespace dxvk {
namespace str { template<typename... A> std::string format(A...) { return { }; } }
struct Logger { static void warn(const std::string&) { } };

class Version {
public:
  Version() = default;
  Version(uint32_t major, uint32_t minor, uint32_t patch)
  : m_raw((uint64_t(major) << 48) | (uint64_t(minor) << 24) | uint64_t(patch)) { }
  bool operator >= (const Version& other) const { return m_raw >= other.m_raw; }
  bool operator <  (const Version& other) const { return m_raw <  other.m_raw; }
  explicit operator bool () const { return m_raw != 0; }
private:
  uint64_t m_raw = 0;
};

struct DxvkAdapter {
  VkDriverIdKHR driverID;
  Version driverVersion;
  bool matchesDriver(VkDriverIdKHR driver, Version minVer, Version maxVer) const {
    bool driverMatches = driver == driverID;
    if (minVer) driverMatches &= driverVersion >= minVer;
    if (maxVer) driverMatches &= driverVersion <  maxVer;
    return driverMatches;
  }
  bool matchesDriver(VkDriverIdKHR driver) const { return driver == driverID; }
};

struct Features {
  BOOL doubles = 0;
  HRESULT GetFeatureData(D3D11_FEATURE feature, UINT, void* data) const {
    if (feature == D3D11_FEATURE_DOUBLES)
      static_cast<D3D11_FEATURE_DATA_DOUBLES*>(data)->DoublePrecisionFloatShaderOps = doubles;
    return S_OK;
  }
};

struct Key { std::string toString() const { return { }; } };

struct Device {
  DxvkAdapter adapter = { };
  const DxvkAdapter* m_dxvkAdapter = &adapter;
  Features m_deviceFeatures;
  Key ShaderKey;

  HRESULT validate(dxbc_spv::dxbc::OpCode opcode) {
    switch (opcode) {
@CASE@ break;
      default:
        break;
    }
    return S_OK;
  }
};
}

using namespace dxvk;

struct Case { const char* name; VkDriverIdKHR driver; Version version; BOOL doubles; HRESULT expected; };

int main() {
  const Case cases[] = {
    { "Turnip 26.0 without fp64", VK_DRIVER_ID_MESA_TURNIP, Version(26, 0, 0), 0, S_OK },
    { "Turnip 26.99.99 without fp64", VK_DRIVER_ID_MESA_TURNIP, Version(26, 99, 99), 0, S_OK },
    { "Turnip 25.3 without fp64", VK_DRIVER_ID_MESA_TURNIP, Version(25, 3, 6), 0, E_INVALIDARG },
    { "Qualcomm proprietary without fp64", VK_DRIVER_ID_QUALCOMM_PROPRIETARY, Version(512, 800, 0), 0, E_INVALIDARG },
    { "PanVK 26.0 without fp64", VK_DRIVER_ID_MESA_PANVK, Version(26, 0, 0), 0, E_INVALIDARG },
    { "RADV with fp64", VK_DRIVER_ID_MESA_RADV, Version(25, 0, 0), 1, S_OK },
  };
  const dxbc_spv::dxbc::OpCode fp64[] = { @FP64@ };
  int failures = 0;
  for (const auto& c : cases) {
    Device device;
    device.adapter.driverID = c.driver;
    device.adapter.driverVersion = c.version;
    device.m_deviceFeatures.doubles = c.doubles;
    for (auto opcode : fp64) {
      if (device.validate(opcode) != c.expected) {
        std::fprintf(stderr, "FAIL %s: fp64 opcode %d returned the wrong result\n", c.name, int(opcode));
        failures++;
      }
    }
    if (device.validate(dxbc_spv::dxbc::OpCode::eNop) != S_OK) {
      std::fprintf(stderr, "FAIL %s: a shader without fp64 was rejected\n", c.name);
      failures++;
    }
  }
  if (failures)
    return 2;
  std::puts("PASS: fp64 shaders are accepted on Turnip 26.0 and newer and wherever doubles are supported, and rejected elsewhere");
  return 0;
}
'''

REQUIRED = ('eDMov', 'eDAdd', 'eDMul', 'eDFma', 'eDDiv', 'eDtoF', 'eFtoD', 'eDEq')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('source', type=Path)
    args = parser.parse_args()
    text = args.source.read_text()
    block = function(text, 'case dxbc_spv::dxbc::OpCode::eDMov:')
    if 'D3D11_FEATURE_DOUBLES' not in block:
        print('FAIL: the fp64 shader validation block was not found', file=sys.stderr)
        return 2
    opcodes = list(dict.fromkeys(re.findall(r'case dxbc_spv::dxbc::OpCode::(\w+):', block)))
    missing = [name for name in REQUIRED if name not in opcodes]
    if missing:
        print('FAIL: the fp64 validation block lacks ' + ', '.join(missing), file=sys.stderr)
        return 2
    code = (HARNESS.replace('@OPCODES@', ', '.join(opcodes))
            .replace('@FP64@', ', '.join('dxbc_spv::dxbc::OpCode::' + name for name in opcodes))
            .replace('@CASE@', block))
    with tempfile.TemporaryDirectory(prefix='dxvk-fp64-') as directory:
        cpp = Path(directory) / 'fp64.cpp'
        exe = Path(directory) / 'fp64'
        cpp.write_text(code)
        subprocess.run([os.environ.get('HOST_CXX', 'c++'), '-std=c++17', '-Wall', '-Wextra', str(cpp), '-o', str(exe)], check=True)
        return subprocess.run([str(exe)]).returncode


if __name__ == '__main__':
    raise SystemExit(main())

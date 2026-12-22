#include "surface_format_list.h"

#include <array>
#include <cassert>

static constexpr std::array<VkSurfaceFormatKHR, 4> s_Driver = {{
	{ VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
	{ VK_FORMAT_R16G16B16A16_SFLOAT, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
	{ VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
	{ VK_FORMAT_A2R10G10B10_UNORM_PACK32, VK_COLOR_SPACE_PASS_THROUGH_EXT },
}};

static constexpr std::array<VkSurfaceFormatKHR, 1> s_Hdr = {{
	{ VK_FORMAT_R16G16B16A16_SFLOAT, VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT },
}};

template <typename Entry>
static VkResult driver( uint32_t *pCount, Entry *pEntries )
{
	if ( !pEntries )
	{
		*pCount = s_Driver.size();
		return VK_SUCCESS;
	}
	assert( *pCount == s_Driver.size() );
	for ( size_t i = 0; i < s_Driver.size(); i++ )
	{
		SurfaceFormatList::surfaceFormat( pEntries[ i ] ) = s_Driver[ i ];
		if constexpr ( requires { pEntries[ i ].pNext; } )
		{
			assert( pEntries[ i ].sType == VK_STRUCTURE_TYPE_SURFACE_FORMAT_2_KHR );
			if ( pEntries[ i ].pNext )
				static_cast<VkImageCompressionPropertiesEXT *>( pEntries[ i ].pNext )->imageCompressionFlags = 10 + i;
		}
	}
	return VK_SUCCESS;
}

int main()
{
	const auto query = driver<VkSurfaceFormatKHR>;
	std::array<VkSurfaceFormatKHR, 16> out;

	uint32_t count = 0;
	assert( SurfaceFormatList::list<VkSurfaceFormatKHR>( query, true, {}, &count, nullptr ) == VK_SUCCESS && count == 2 );
	count = out.size();
	assert( SurfaceFormatList::list( query, true, {}, &count, out.data() ) == VK_SUCCESS && count == 2 );
	assert( out[ 0 ].format == VK_FORMAT_B8G8R8A8_UNORM && out[ 1 ].format == VK_FORMAT_A2B10G10R10_UNORM_PACK32 );

	count = out.size();
	assert( SurfaceFormatList::list( query, false, {}, &count, out.data() ) == VK_SUCCESS && count == 4 );

	count = out.size();
	assert( SurfaceFormatList::list( query, true, s_Hdr, &count, out.data() ) == VK_SUCCESS && count == 3 );
	assert( out[ 2 ].format == VK_FORMAT_R16G16B16A16_SFLOAT && out[ 2 ].colorSpace == VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT );

	count = 1;
	assert( SurfaceFormatList::list( query, true, s_Hdr, &count, out.data() ) == VK_INCOMPLETE && count == 1 );

	std::array<VkImageCompressionPropertiesEXT, 3> compression = {};
	std::array<VkSurfaceFormat2KHR, 3> out2;
	for ( size_t i = 0; i < out2.size(); i++ )
		out2[ i ] = { VK_STRUCTURE_TYPE_SURFACE_FORMAT_2_KHR, &compression[ i ], {} };
	count = out2.size();
	assert( SurfaceFormatList::list( driver<VkSurfaceFormat2KHR>, true, s_Hdr, &count, out2.data() ) == VK_SUCCESS && count == 3 );
	assert( out2[ 1 ].surfaceFormat.format == VK_FORMAT_A2B10G10R10_UNORM_PACK32 && out2[ 1 ].pNext == &compression[ 1 ] );
	assert( compression[ 0 ].imageCompressionFlags == 10 && compression[ 1 ].imageCompressionFlags == 12 && compression[ 2 ].imageCompressionFlags == 0 );

	const auto grown = [&]( uint32_t *pCount, VkSurfaceFormatKHR *pFormats )
	{
		const VkResult result = query( pCount, pFormats );
		return pFormats ? VK_INCOMPLETE : result;
	};
	count = out.size();
	assert( SurfaceFormatList::list( grown, true, {}, &count, out.data() ) == VK_INCOMPLETE && count == 2 );

	const auto lost = []( uint32_t *, VkSurfaceFormatKHR * ) { return VK_ERROR_SURFACE_LOST_KHR; };
	count = out.size();
	assert( SurfaceFormatList::list( lost, true, s_Hdr, &count, out.data() ) == VK_ERROR_SURFACE_LOST_KHR );
}

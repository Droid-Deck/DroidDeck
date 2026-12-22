#include "composite_only_format.h"

#include <cassert>
#include <initializer_list>

static bool offered( uint32_t uFormat, std::initializer_list<uint32_t> hostFormats )
{
	return composite_only_format( uFormat, [&]( uint32_t uHost )
	{
		for ( uint32_t uSupported : hostFormats )
			if ( uSupported == uHost )
				return true;
		return false;
	} );
}

int main()
{
	for ( uint32_t uFormat : { DRM_FORMAT_ABGR16161616F, DRM_FORMAT_XBGR16161616F, DRM_FORMAT_ARGB2101010, DRM_FORMAT_XRGB2101010 } )
	{
		assert( offered( uFormat, { DRM_FORMAT_XRGB8888, DRM_FORMAT_XBGR2101010 } ) );
		assert( !offered( uFormat, { DRM_FORMAT_XRGB8888, DRM_FORMAT_XBGR8888 } ) );
		assert( !offered( uFormat, { DRM_FORMAT_XBGR2101010, uFormat } ) );
	}
	for ( uint32_t uFormat : { DRM_FORMAT_XRGB8888, DRM_FORMAT_NV12, DRM_FORMAT_XBGR2101010, DRM_FORMAT_ABGR16161616 } )
		assert( !offered( uFormat, { DRM_FORMAT_XBGR2101010 } ) );
}

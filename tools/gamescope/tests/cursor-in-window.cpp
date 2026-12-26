#include "cursor_in_window.h"

#include <cassert>

int main()
{
	assert( cursor_in_window( 0, 0, false ) == 0 );
	assert( cursor_in_window( 640, 0, false ) == 640 );
	assert( cursor_in_window( 290, 290, false ) == 0 );
	assert( cursor_in_window( 930, 290, false ) == 640 );
	assert( cursor_in_window( 10, -40, false ) == 50 );
	assert( cursor_in_window( 640, 290, true ) == 640 );

	const int origins[] = { 0, 290, -40 };
	for ( int origin : origins )
	{
		for ( int position = origin; position <= origin + 900; position += 75 )
		{
			const int inside = cursor_in_window( position, origin, false );
			const float scale = 1.5f, offset = 285.0f;
			assert( cursor_on_output( inside, 900, scale, offset, false ) == inside * scale + offset );
			const float picture = offset + zoom_shift( 900, inside, scale );
			const float arrow = cursor_on_output( inside, 900, scale, offset, true );
			assert( arrow == picture + inside * scale );
			assert( arrow == 450 * scale + offset );
		}
	}

	const float pointers[] = { 0.0f, 480.0f, 1919.0f };
	const int hotspots[] = { 0, 8, 31 };
	const float cursorScales[] = { 1.0f, 1.5f, 2.0f };
	for ( float pointer : pointers )
		for ( int hotspot : hotspots )
			for ( float cursorScale : cursorScales )
				assert( cursor_image_origin( pointer, hotspot, cursorScale ) + hotspot * cursorScale == pointer );
}

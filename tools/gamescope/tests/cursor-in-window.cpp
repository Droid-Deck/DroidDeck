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
}

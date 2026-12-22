#include "screen_fit.h"

#include <cassert>

static void expect( screen_fit_t fit, int width, int height, bool fits )
{
	assert( fit.width == width && fit.height == height && fit.fits == fits );
}

int main()
{
	assert( screen_fit_single_axis( false, true, false ) );
	assert( screen_fit_single_axis( false, false, false ) );
	assert( screen_fit_single_axis( true, false, false ) );
	assert( !screen_fit_single_axis( true, true, false ) );
	assert( !screen_fit_single_axis( false, true, true ) );

	expect( screen_fit( 0, 0, 900, 800, 1280, 720, true ), 1280, 800, false );
	expect( screen_fit( 190, -40, 900, 800, 1280, 720, true ), 1280, 800, false );
	expect( screen_fit( 0, 0, 1500, 600, 1280, 720, true ), 1500, 720, false );
	expect( screen_fit( 0, 0, 900, 800, 1280, 720, false ), 0, 0, false );
	expect( screen_fit( 0, 0, 1366, 768, 1280, 720, false ), 1366, 768, false );
	expect( screen_fit( 8, 8, 1366, 768, 1280, 720, false ), 0, 0, false );
	expect( screen_fit( 1, 25, 1050, 666, 1280, 720, true ), 1280, 720, true );
	expect( screen_fit( 0, 0, 1280, 720, 1280, 720, false ), 1280, 720, true );
	expect( screen_fit( 0, 0, 0, 0, 1280, 720, false ), 1280, 720, true );
	expect( screen_fit( 0, 0, 900, 9000, 1280, 720, true ), 0, 0, false );

	const screen_fit_t desktop = screen_fit( 0, 0, 900, 800, 1280, 720, true );
	const screen_fit_t steam_game = screen_fit( 0, 0, 900, 800, 1280, 720, false );
	const screen_fit_t covering = screen_fit( 0, 0, 1366, 768, 1280, 720, false );
	const screen_fit_t moved = screen_fit( 8, 8, 1366, 768, 1280, 720, false );
	const screen_fit_t small = screen_fit( 0, 0, 800, 600, 1280, 720, false );
	assert( screen_fit_next( desktop, false, false ) == screen_fit_step::grow );
	assert( screen_fit_next( desktop, true, true ) == screen_fit_step::grow );
	assert( screen_fit_next( steam_game, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( steam_game, false, false ) == screen_fit_step::keep );
	assert( screen_fit_next( covering, false, false ) == screen_fit_step::grow );
	assert( screen_fit_next( covering, true, false ) == screen_fit_step::grow );
	assert( screen_fit_next( moved, true, true ) == screen_fit_step::keep );
	assert( screen_fit_next( moved, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( small, true, true ) == screen_fit_step::restore );
	assert( screen_fit_next( small, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( small, false, false ) == screen_fit_step::keep );
}

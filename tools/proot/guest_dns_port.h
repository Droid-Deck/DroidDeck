#ifndef DROIDDECK_GUEST_DNS_PORT_H
#define DROIDDECK_GUEST_DNS_PORT_H

#include <fcntl.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <unistd.h>

#define GUEST_DNS_PORT 53

union guest_dns_address {
	struct sockaddr any;
	struct sockaddr_in in;
	struct sockaddr_in6 in6;
	struct sockaddr_storage storage;
};

static inline in_port_t guest_dns_read_port(const char *path)
{
	char text[16];
	ssize_t length;
	long port;
	int fd;

	if (path == NULL)
		return 0;

	fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
	if (fd < 0)
		return 0;
	length = read(fd, text, sizeof(text) - 1);
	close(fd);
	if (length <= 0)
		return 0;
	text[length] = '\0';

	port = strtol(text, NULL, 10);
	return port > 0 && port <= UINT16_MAX ? htons(port) : 0;
}

static inline in_port_t *guest_dns_loopback_port(union guest_dns_address *address, size_t size)
{
	if (size >= sizeof(address->in) && address->any.sa_family == AF_INET) {
		return (ntohl(address->in.sin_addr.s_addr) >> 24) == IN_LOOPBACKNET
			? &address->in.sin_port : NULL;
	}

	if (size >= sizeof(address->in6) && address->any.sa_family == AF_INET6) {
		const struct in6_addr *host = &address->in6.sin6_addr;

		return IN6_IS_ADDR_LOOPBACK(host)
			|| (IN6_IS_ADDR_V4MAPPED(host) && host->s6_addr[12] == IN_LOOPBACKNET)
			? &address->in6.sin6_port : NULL;
	}

	return NULL;
}

#endif

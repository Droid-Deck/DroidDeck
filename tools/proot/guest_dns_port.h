#ifndef DROIDDECK_GUEST_DNS_PORT_H
#define DROIDDECK_GUEST_DNS_PORT_H

#include <fcntl.h>
#include <stdbool.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#define GUEST_DNS_PORT 53

union guest_dns_address {
	struct sockaddr any;
	struct sockaddr_in in;
	struct sockaddr_in6 in6;
	struct sockaddr_storage storage;
};

struct guest_dns_socket {
	ino_t inode;
	in_port_t port;
	struct guest_dns_socket *next;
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
		return address->in.sin_addr.s_addr == htonl(INADDR_LOOPBACK)
			? &address->in.sin_port : NULL;
	}

	if (size >= sizeof(address->in6) && address->any.sa_family == AF_INET6) {
		const struct in6_addr *host = &address->in6.sin6_addr;
		const in_addr_t loopback = htonl(INADDR_LOOPBACK);

		return IN6_IS_ADDR_LOOPBACK(host)
			|| (IN6_IS_ADDR_V4MAPPED(host) && memcmp(host->s6_addr + 12, &loopback, sizeof(loopback)) == 0)
			? &address->in6.sin6_port : NULL;
	}

	return NULL;
}

static inline ino_t guest_dns_socket_inode(pid_t pid, int fd)
{
	char link[40];
	struct stat status;

	snprintf(link, sizeof(link), "/proc/%d/fd/%d", (int) pid, fd);
	return stat(link, &status) == 0 && S_ISSOCK(status.st_mode) ? status.st_ino : 0;
}

static inline void guest_dns_forget(struct guest_dns_socket **sockets, ino_t inode)
{
	struct guest_dns_socket **entry = sockets;

	while (*entry != NULL) {
		if ((*entry)->inode == inode) {
			struct guest_dns_socket *old = *entry;
			*entry = old->next;
			free(old);
			return;
		}
		entry = &(*entry)->next;
	}
}

static inline int guest_dns_remember(struct guest_dns_socket **sockets, ino_t inode, in_port_t port)
{
	struct guest_dns_socket *entry;

	if (inode == 0)
		return 0;
	for (entry = *sockets; entry != NULL; entry = entry->next) {
		if (entry->inode == inode) {
			entry->port = port;
			return 1;
		}
	}
	entry = malloc(sizeof(*entry));
	if (entry == NULL)
		return 0;
	entry->inode = inode;
	entry->port = port;
	entry->next = *sockets;
	*sockets = entry;
	return 1;
}

static inline int guest_dns_was_redirected(const struct guest_dns_socket *sockets, ino_t inode, in_port_t port)
{
	const struct guest_dns_socket *entry;

	for (entry = sockets; inode != 0 && entry != NULL; entry = entry->next) {
		if (entry->inode == inode)
			return entry->port == port;
	}
	return 0;
}

#endif

#ifndef DROIDDECK_GUEST_DNS_PORT_H
#define DROIDDECK_GUEST_DNS_PORT_H

#include <dirent.h>
#include <errno.h>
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
#define GUEST_DNS_SOCKETS_CHECKED 256

union guest_dns_address {
	struct sockaddr any;
	struct sockaddr_in in;
	struct sockaddr_in6 in6;
	struct sockaddr_storage storage;
};

struct guest_dns_socket {
	ino_t inode;
	in_port_t port;
	bool open;
	struct guest_dns_socket *next;
};

static inline in_port_t guest_dns_read_port(const char *text)
{
	char *end;
	long port;

	if (text == NULL || *text == '\0')
		return 0;
	port = strtol(text, &end, 10);
	if (end == text || (*end != '\0' && *end != '\n') || port <= 0 || port > UINT16_MAX)
		return 0;
	return htons(port);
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

static inline void guest_dns_keep_unlisted(struct guest_dns_socket *sockets)
{
	if (errno == ENOENT || errno == ESRCH || errno == EACCES)
		return;
	for (; sockets != NULL; sockets = sockets->next)
		sockets->open = true;
}

static inline void guest_dns_mark_open(struct guest_dns_socket *sockets, int pid, int task)
{
	struct guest_dns_socket *known;
	struct dirent *file;
	char text[64];
	DIR *files;

	snprintf(text, sizeof(text), "/proc/%d/task/%d/fd", pid, task);
	files = opendir(text);
	if (files == NULL)
		guest_dns_keep_unlisted(sockets);
	while (files != NULL && (file = readdir(files)) != NULL) {
		const ssize_t length = readlinkat(dirfd(files), file->d_name, text, sizeof(text) - 1);
		unsigned long inode;

		text[length > 0 ? length : 0] = '\0';
		if (sscanf(text, "socket:[%lu]", &inode) != 1)
			continue;
		for (known = sockets; known != NULL; known = known->next)
			known->open |= known->inode == inode;
	}
	if (files != NULL)
		closedir(files);
}

static inline size_t guest_dns_drop_closed(struct guest_dns_socket **sockets)
{
	DIR *processes = opendir("/proc");
	struct guest_dns_socket **entry = sockets;
	struct guest_dns_socket *known;
	struct dirent *process;
	size_t kept = 0;

	for (known = *sockets; known != NULL; known = known->next)
		known->open = processes == NULL;
	while (processes != NULL && (process = readdir(processes)) != NULL) {
		const int pid = atoi(process->d_name);
		struct dirent *thread;
		char text[40];
		DIR *threads;

		snprintf(text, sizeof(text), "/proc/%d/task", pid);
		threads = pid > 0 ? opendir(text) : NULL;
		if (pid > 0 && threads == NULL)
			guest_dns_keep_unlisted(*sockets);
		while (threads != NULL && (thread = readdir(threads)) != NULL) {
			const int task = atoi(thread->d_name);

			if (task > 0)
				guest_dns_mark_open(*sockets, pid, task);
		}
		if (threads != NULL)
			closedir(threads);
	}
	if (processes != NULL)
		closedir(processes);

	while ((known = *entry) != NULL) {
		if (known->open) {
			entry = &known->next;
			kept++;
		} else {
			*entry = known->next;
			free(known);
		}
	}
	return kept;
}

static inline int guest_dns_remember(struct guest_dns_socket **sockets, ino_t inode, in_port_t port)
{
	static size_t limit = GUEST_DNS_SOCKETS_CHECKED;
	struct guest_dns_socket *entry;
	size_t count = 0;

	if (inode == 0)
		return 0;
	for (entry = *sockets; entry != NULL; entry = entry->next) {
		if (entry->inode == inode) {
			entry->port = port;
			return 1;
		}
		count++;
	}
	if (count >= limit) {
		count = guest_dns_drop_closed(sockets);
		limit = count * 2 > GUEST_DNS_SOCKETS_CHECKED ? count * 2 : GUEST_DNS_SOCKETS_CHECKED;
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

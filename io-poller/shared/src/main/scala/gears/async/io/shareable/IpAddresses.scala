package gears.async.io
package shareable

/** IP address helpers shared across backends. */
private[io] object IpAddresses {

  private def isMapped(bytes: IArray[Byte]): Boolean =
    bytes.length == 16 && (0 until 10).forall(bytes(_) == 0) && bytes(10) == -1 && bytes(11) == -1

  extension (address: IpAddress) {

    /** Unwraps an unscoped IPv4-mapped IPv6 address (`::ffff:a.b.c.d`, as reported by dual-stack IPv6 sockets for IPv4
      * peers) to its corresponding IPv4 `IpAddress`; returns `address` unchanged otherwise.
      */
    def toUnMappedV4: IpAddress =
      if address.protocol == Protocol.IPv6 && address.scopeId == 0 && isMapped(address.bytes) then
        IpAddress(Protocol.IPv4, address.bytes.drop(12))
      else address
  }

  extension (address: IpSocketAddress) {

    /** Converts an IPv4 `IpSocketAddress` to an IPv4-mapped IPv6 address so a dual-stack IPv6 socket can address it;
      * returns `address` unchanged otherwise.
      */
    def toMappedV6: IpSocketAddress = address.address.protocol match {
      case Protocol.IPv4 =>
        val v4 = address.address.bytes
        val bytes = IArray.from(Array.fill[Byte](10)(0) ++ Array[Byte](-1, -1) ++ v4.toArray)
        IpSocketAddress(IpAddress(Protocol.IPv6, bytes), address.port)
      case Protocol.IPv6 => address
    }
  }

  extension (local: IpSocketAddress | Null) {

    /** Validates that `local` (if non-null) and `remote` use the same IP protocol when building a datagram operation.
      */
    def pairedWith(remote: IpSocketAddress): (IpSocketAddress | Null, IpSocketAddress) = {
      if local != null && local.address.protocol != remote.address.protocol then
        throw new IllegalArgumentException(s"The local and remote addresses are of different families: $local, $remote")
      (local, remote)
    }
  }
}

package me.apika.apikaprobe.spatial;

/**
 * Duck interface mixed into the entity section callbacks: gives an entity
 * the section it currently sits in, so a bounding box change can be
 * reported there without a lookup.
 */
public interface SectionHolder {
	SectionExtents ferrite$extents();
}

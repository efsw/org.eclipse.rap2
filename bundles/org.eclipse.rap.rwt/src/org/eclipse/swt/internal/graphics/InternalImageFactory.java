/*******************************************************************************
 * Copyright (c) 2010, 2023 EclipseSource and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *    EclipseSource - initial API and implementation
 *    Frank Appel - replaced singletons and static fields (Bug 337787)
 ******************************************************************************/
package org.eclipse.swt.internal.graphics;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

import org.eclipse.rap.rwt.internal.application.ApplicationContextImpl;
import org.eclipse.rap.rwt.internal.service.ContextProvider;
import org.eclipse.rap.rwt.internal.util.SharedInstanceBuffer;
import org.eclipse.rap.rwt.service.ResourceManager;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.graphics.RGB;


/**
 * Creates the internal images, and keeps a generated one registered only as long as it is used.
 * <p>
 * A generated image - one created from image data, a stream or a file - is a resource named after
 * its content, shared by all the images with the same content in all the sessions. Each
 * {@link #findInternalImage(ImageData)} (and the stream and file variants) acquires a reference to
 * it, that the caller gives back with {@link #releaseInternalImage(InternalImage)}: when the last
 * reference is given back, the resource is unregistered and its file deleted. The images looked up
 * by key ({@link #findInternalImage(String, InputStream)}, the factory images that cannot be
 * disposed) pin the resource instead, until {@link #destroyInternalImage(String)}.
 * </p>
 * <p>
 * Setting the system property {@value #RELEASE_IMAGES_PROPERTY} to <code>false</code> keeps every
 * generated image registered for the life of the application, as it was before.
 * </p>
 */
public class InternalImageFactory {

  /**
   * System property that switches the release of the generated images off, when set to
   * <code>false</code>. Read once, when the application context starts.
   */
  public static final String RELEASE_IMAGES_PROPERTY = "org.eclipse.rap.rwt.releaseImages";

  /** Length of the content hash in the resource name, in bytes: 128 bits */
  private static final int HASH_LENGTH = 16;

  private final SharedInstanceBuffer<String, InternalImage> keyCache;
  private final Map<String, Entry> generated;
  private final Object lock;
  private final boolean releaseEnabled;

  public InternalImageFactory() {
    keyCache = new SharedInstanceBuffer<>();
    generated = new HashMap<>();
    lock = new Object();
    releaseEnabled = !"false".equalsIgnoreCase( System.getProperty( RELEASE_IMAGES_PROPERTY ) );
  }

  /**
   * @return <code>false</code> when the generated images are never released
   *         (see {@link #RELEASE_IMAGES_PROPERTY})
   */
  public boolean isReleaseEnabled() {
    return releaseEnabled;
  }

  /**
   * Acquires a reference to the image read from the file: give it back with
   * {@link #releaseInternalImage(InternalImage)}.
   */
  public InternalImage findInternalImage( String fileName ) {
    try( InputStream stream = new FileInputStream( fileName ) ) {
      return findInternalImage( stream );
    } catch( IOException ioe ) {
      throw new SWTException( SWT.ERROR_IO, ioe.getMessage() );
    }
  }

  /**
   * Acquires a reference to the image read from the stream: give it back with
   * {@link #releaseInternalImage(InternalImage)}.
   */
  public InternalImage findInternalImage( InputStream stream ) {
    BufferedInputStream bufferedStream = new BufferedInputStream( stream );
    ImageData imageData = readImageData( bufferedStream );
    return acquire( imageData, () -> bufferedStream, false );
  }

  /**
   * Acquires a reference to the image with the given data: give it back with
   * {@link #releaseInternalImage(InternalImage)}.
   */
  public InternalImage findInternalImage( ImageData imageData ) {
    return acquire( imageData, () -> createInputStream( imageData ), false );
  }

  /**
   * The image registered under the key: the first call reads the stream, the following ones return
   * the same image without reading it. The image stays registered until
   * {@link #destroyInternalImage(String)}.
   */
  InternalImage findInternalImage( String key, InputStream inputStream ) {
    return keyCache.get( key, k -> {
      BufferedInputStream bufferedStream = new BufferedInputStream( inputStream );
      ImageData imageData = readImageData( bufferedStream );
      return acquire( imageData, () -> bufferedStream, true );
    } );
  }

  /**
   * Acquires one more reference to an image already obtained from this factory, as a copy of an
   * image does.
   *
   * @return <code>true</code> if a reference has been acquired, to be given back with
   *         {@link #releaseInternalImage(InternalImage)}; <code>false</code> if the image is not a
   *         generated one (an external image), and there is nothing to give back
   */
  public boolean acquireInternalImage( InternalImage internalImage ) {
    synchronized( lock ) {
      Entry entry = generated.get( internalImage.getResourceName() );
      if( entry == null || entry.image != internalImage ) {
        return false;
      }
      entry.references++;
      return true;
    }
  }

  /**
   * Gives back a reference acquired with <code>findInternalImage</code> or
   * {@link #acquireInternalImage(InternalImage)}. The last reference unregisters the resource,
   * unless it is pinned by a key.
   */
  public void releaseInternalImage( InternalImage internalImage ) {
    if( !releaseEnabled ) {
      return;
    }
    synchronized( lock ) {
      String name = internalImage.getResourceName();
      Entry entry = generated.get( name );
      if( entry == null || entry.image != internalImage || entry.references == 0 ) {
        return;
      }
      entry.references--;
      removeIfUnused( name, entry );
    }
  }

  /**
   * Removes the image registered under the key. The resource is unregistered unless another image
   * still uses it.
   */
  public void destroyInternalImage( String key ) {
    InternalImage internalImage = keyCache.remove( key );
    if( internalImage == null ) {
      return;
    }
    synchronized( lock ) {
      String name = internalImage.getResourceName();
      Entry entry = generated.get( name );
      if( entry == null || entry.image != internalImage || entry.pins == 0 ) {
        return;
      }
      entry.pins--;
      removeIfUnused( name, entry );
    }
  }

  /**
   * @return the number of generated images currently registered (for tests and statistics)
   */
  public int getGeneratedImageCount() {
    synchronized( lock ) {
      return generated.size();
    }
  }

  private InternalImage acquire( ImageData imageData,
                                 Supplier<InputStream> streamSupplier,
                                 boolean pin )
  {
    // the hash is computed outside of the lock: it reads all the pixels
    String path = createGeneratedImagePath( imageData );
    synchronized( lock ) {
      Entry entry = generated.get( path );
      if( entry == null ) {
        ApplicationContextImpl applicationContext = ContextProvider.getApplicationContext();
        ResourceManager resourceManager = applicationContext.getResourceManager();
        resourceManager.register( path, streamSupplier.get() );
        InternalImage image = new InternalImage( path, imageData.width, imageData.height, false );
        entry = new Entry( image, resourceManager, applicationContext.getImageDataFactory() );
        generated.put( path, entry );
      }
      if( pin ) {
        entry.pins++;
      } else {
        entry.references++;
      }
      return entry.image;
    }
  }

  // to be called holding the lock: the next acquire must not find a resource that is being removed
  private void removeIfUnused( String name, Entry entry ) {
    if( entry.references == 0 && entry.pins == 0 ) {
      generated.remove( name );
      entry.imageDataFactory.forgetImageData( entry.image );
      entry.resourceManager.unregister( name );
    }
  }

  static ImageData readImageData( InputStream stream ) throws SWTException {
    ////////////////////////////////////////////////////////////////////////////
    // TODO: [fappel] Image size calculation and resource registration both
    //                read the input stream. Because of this I use a workaround
    //                with a BufferedInputStream. Resetting it after reading the
    //                image size enables the ResourceManager to reuse it for
    //                registration. Note that the order is crucial here, since
    //                the ResourceManager seems to close the stream (shrug).
    //                It would be nice to find a solution without reading the
    //                stream twice.
    stream.mark( Integer.MAX_VALUE );
    ImageData result = new ImageData( stream );
    try {
      stream.reset();
    } catch( IOException shouldNotHappen ) {
      String msg = "Could not reset input stream after reading image";
      throw new RuntimeException( msg, shouldNotHappen );
    }
    return result;
  }

  static InputStream createInputStream( ImageData imageData ) {
    ImageLoader imageLoader = new ImageLoader();
    ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
    imageLoader.data = new ImageData[] { imageData };
    imageLoader.save( outputStream, getOutputFormat( imageData ) );
    byte[] bytes = outputStream.toByteArray();
    return new ByteArrayInputStream( bytes );
  }

  private static int getOutputFormat( ImageData imageData ) {
    int result = imageData.type;
    if( imageData.type == SWT.IMAGE_UNDEFINED ) {
      result = SWT.IMAGE_PNG;
    }
    return result;
  }

  static String createGeneratedImagePath( ImageData data ) {
    int outputFormat = getOutputFormat( data );
    String extension;
    switch( outputFormat ) {
      case SWT.IMAGE_BMP:
      case SWT.IMAGE_BMP_RLE:
        extension = ".bmp";
        break;
      case SWT.IMAGE_GIF:
        extension = ".gif";
        break;
      case SWT.IMAGE_JPEG:
        extension = ".jpg";
        break;
      case SWT.IMAGE_TIFF:
        extension = ".tif";
        break;
      case SWT.IMAGE_ICO:
        extension = ".ico";
        break;
      case SWT.IMAGE_PNG:
      default:
        extension = ".png";
        break;
    }
    String hash = getHash( data ) + extension;
    return "generated/" + hash;
  }

  /*
   * The name of a generated image is a hash of its content: two images with the same name are the
   * same image, and the second one is shown with the file of the first. A 32 bit checksum (the CRC32
   * used before) gives a collision in about one case out of a hundred with ten thousand different
   * images, so the hash is a SHA-256, cut to 128 bits and written in lower case hexadecimal (the
   * file system may ignore the case).
   *
   * All of the parts of the ImageData go into the hash, the numbers with all of their bytes. For
   * parts that may be null, a unique salt is added to avoid collisions in rare cases: the alphaData
   * of one image and the same bytes as maskData of another must not give the same hash.
   */
  static String getHash( ImageData imageData ) {
    MessageDigest digest = createDigest();
    if( imageData.data != null ) {
      updateInt( digest, 1 );
      updateBytes( digest, imageData.data );
    }
    if( imageData.alphaData != null ) {
      updateInt( digest, 2 );
      updateBytes( digest, imageData.alphaData );
    }
    if( imageData.maskData != null ) {
      updateInt( digest, 3 );
      updateBytes( digest, imageData.maskData );
    }
    if( imageData.palette != null ) {
      updateInt( digest, 4 );
      if( imageData.palette.isDirect ) {
        updateInt( digest, 5 );
        updateInt( digest, imageData.palette.redMask );
        updateInt( digest, imageData.palette.greenMask );
        updateInt( digest, imageData.palette.blueMask );
      } else {
        updateInt( digest, 6 );
        RGB[] rgb = imageData.palette.getRGBs();
        updateInt( digest, rgb.length );
        for( int i = 0; i < rgb.length; i++ ) {
          updateInt( digest, rgb[ i ].red );
          updateInt( digest, rgb[ i ].green );
          updateInt( digest, rgb[ i ].blue );
        }
      }
    }
    updateInt( digest, imageData.alpha );
    updateInt( digest, imageData.transparentPixel );
    updateInt( digest, imageData.type );
    updateInt( digest, imageData.bytesPerLine );
    updateInt( digest, imageData.scanlinePad );
    updateInt( digest, imageData.maskPad );
    updateInt( digest, imageData.x );
    updateInt( digest, imageData.y );
    updateInt( digest, imageData.width );
    updateInt( digest, imageData.height );
    updateInt( digest, imageData.depth );
    updateInt( digest, imageData.delayTime );
    updateInt( digest, imageData.disposalMethod );
    byte[] hash = digest.digest();
    return HexFormat.of().formatHex( hash, 0, HASH_LENGTH );
  }

  private static MessageDigest createDigest() {
    try {
      return MessageDigest.getInstance( "SHA-256" );
    } catch( NoSuchAlgorithmException shouldNotHappen ) {
      // every Java platform must support SHA-256
      throw new IllegalStateException( shouldNotHappen );
    }
  }

  private static void updateBytes( MessageDigest digest, byte[] bytes ) {
    // the length separates the parts: the end of one cannot be read as the start of the next
    updateInt( digest, bytes.length );
    digest.update( bytes );
  }

  private static void updateInt( MessageDigest digest, int value ) {
    digest.update( ( byte )( value >>> 24 ) );
    digest.update( ( byte )( value >>> 16 ) );
    digest.update( ( byte )( value >>> 8 ) );
    digest.update( ( byte )value );
  }

  private static final class Entry {
    final InternalImage image;
    final ResourceManager resourceManager;
    final ImageDataFactory imageDataFactory;
    // the images that hold the resource
    int references;
    // the keys that pin the resource
    int pins;

    Entry( InternalImage image,
           ResourceManager resourceManager,
           ImageDataFactory imageDataFactory )
    {
      this.image = image;
      this.resourceManager = resourceManager;
      this.imageDataFactory = imageDataFactory;
    }
  }
}
